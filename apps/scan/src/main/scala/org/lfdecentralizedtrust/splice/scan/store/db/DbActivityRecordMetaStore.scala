// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.store.db

import com.digitalasset.canton.config.ProcessingTimeout
import com.digitalasset.canton.lifecycle.*
import com.digitalasset.canton.logging.{NamedLoggerFactory, NamedLogging}
import com.digitalasset.canton.resource.DbStorage
import com.digitalasset.canton.tracing.TraceContext
import com.google.common.annotations.VisibleForTesting
import io.grpc.Status
import org.lfdecentralizedtrust.splice.scan.store.ActivityRecordMetaStore
import org.lfdecentralizedtrust.splice.scan.store.ActivityRecordMetaStore.RoundIngestionStatus
import org.lfdecentralizedtrust.splice.store.UpdateHistory
import org.lfdecentralizedtrust.splice.util.FutureUnlessShutdownUtil.futureUnlessShutdownToFuture
import slick.dbio.{DBIO, DBIOAction, Effect, NoStream}
import slick.jdbc.{GetResult, PostgresProfile}
import slick.jdbc.canton.ActionBasedSQLInterpolation.Implicits.actionBasedSQLInterpolationCanton

import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}
import scala.concurrent.{ExecutionContext, Future}

object DbActivityRecordMetaStore {

  /** Code + user ingestion-version pair for the app side only. App meta
    * rows are keyed by `(history_id, code, user)`. The extra side keeps
    * one row per `store_id` and does not version.
    */
  final case class IngestionVersions(code: Int, user: Int)

  /** Metadata row for app-side activity ingestion (TBAR), read from and
    * written to `app_activity_record_meta`. Per-table row types let the
    * two sides diverge in schema without a rename.
    */
  final case class AppActivityRecordMetaT(
      historyId: Long,
      codeVersion: Int,
      userVersion: Int,
      startedIngestingAt: Long,
      earliestIngestedRound: Long,
      lastArchivedRound: Option[Long],
  )

  /** Metadata row for extra-activity ingestion (CIP-0104). One row per
    * `store_id`; no ingestion-version tracking.
    */
  final case class ExtraActivityRecordMetaT(
      storeId: Int,
      startedIngestingAt: Long,
      earliestIngestedRound: Long,
      lastArchivedRound: Option[Long],
  )

  sealed trait MetaCheckResult
  case object InsertMeta extends MetaCheckResult
  case object Resume extends MetaCheckResult
  final case class DowngradeDetected(
      runningCode: Int,
      runningUser: Int,
      storedCode: Int,
      storedUser: Int,
  ) extends MetaCheckResult

  def checkMetaVersions(
      existing: Option[(Int, Int)],
      runningCode: Int,
      runningUser: Int,
  ): MetaCheckResult = existing match {
    case None => InsertMeta
    case Some((storedCode, storedUser)) =>
      if (runningCode < storedCode || runningUser < storedUser)
        DowngradeDetected(runningCode, runningUser, storedCode, storedUser)
      else if (runningCode > storedCode || runningUser > storedUser)
        InsertMeta
      else
        Resume
  }

  /** Four-case branch table for `ingestionStatusForRound`. Pure decision
    * over `(isFirstSv, earliestIngested, roundNumber)`:
    *   - meta present, round within ingested range → `CannotProvide`
    *     (we do not have data; a peer likely does — delegate)
    *   - meta present, round beyond ingested boundary → `Undetermined`
    *     (ingestion catching up; retry)
    *   - meta absent on a late-joining Scan (`!isFirstSv`) → `CannotProvide`
    *   - meta absent on firstSV (startup race before the first insert) →
    *     `Undetermined`
    */
  def ingestionStatusFor(
      isFirstSv: Boolean,
      earliestIngested: Option[Long],
      roundNumber: Long,
  ): RoundIngestionStatus = earliestIngested match {
    case Some(earliest) if roundNumber <= earliest => RoundIngestionStatus.CannotProvide
    case Some(_) => RoundIngestionStatus.Undetermined
    case None if !isFirstSv => RoundIngestionStatus.CannotProvide
    case None => RoundIngestionStatus.Undetermined
  }

  /** Four raw `(earliest_ingested, last_archived)` values — app side and
    * extra side — read in one SQL. Derived accessors apply the merged
    * completeness rule to the four values in pure Scala; SQL's
    * `NULL`-eating `least`/`greatest` and per-side-then-combine ordering
    * both give wrong answers for this rule.
    */
  final case class CombinedMeta(
      appEarliestIngested: Option[Long],
      appLastArchived: Option[Long],
      extraEarliestIngested: Option[Long],
      extraLastArchived: Option[Long],
  ) {

    def earliestIngested: Option[Long] = (appEarliestIngested, extraEarliestIngested) match {
      case (Some(a), Some(e)) => Some(math.max(a, e))
      case _ => None
    }

    def lastArchived: Option[Long] = (appLastArchived, extraLastArchived) match {
      case (Some(a), Some(e)) => Some(math.min(a, e))
      case _ => None
    }

    /** `earliestIngested + 1`, provided the merged `lastArchived` has
      * reached at least that round. First ingested round can be partial.
      */
    def earliestComplete: Option[Long] =
      for {
        ingested <- earliestIngested
        archived <- lastArchived
        complete = ingested + 1
        if archived >= complete
      } yield complete

    /** Merged `lastArchived`, gated by the same non-empty-range check as
      * `earliestComplete` so the two agree on whether any complete round
      * exists at all.
      */
    def latestComplete: Option[Long] =
      for {
        ingested <- earliestIngested
        archived <- lastArchived
        complete = ingested + 1
        if archived >= complete
      } yield archived

    /** `CannotProvide` if either side would answer `CannotProvide` on
      * its own (via `ingestionStatusFor`); otherwise `Undetermined`.
      * Combining per-side answers (rather than collapsing to a single
      * `ingestionStatusFor(earliestIngested, round)`) preserves the
      * definitive `CannotProvide` from one side when the other has no
      * meta yet.
      */
    def ingestionStatus(isFirstSv: Boolean, round: Long): RoundIngestionStatus = {
      val appStatus = ingestionStatusFor(isFirstSv, appEarliestIngested, round)
      val extraStatus = ingestionStatusFor(isFirstSv, extraEarliestIngested, round)
      if (
        appStatus == RoundIngestionStatus.CannotProvide ||
        extraStatus == RoundIngestionStatus.CannotProvide
      ) RoundIngestionStatus.CannotProvide
      else RoundIngestionStatus.Undetermined
    }
  }

  object CombinedMeta {
    val Empty: CombinedMeta = CombinedMeta(None, None, None, None)
  }
}

/** The concrete row stores (`DbAppActivityRecordStore`,
  * `DbExtraActivityRecordStore`) do not touch their meta tables; they
  * consume the per-side meta helpers here.
  *
  * Combine semantics (see `CombinedMeta` for the pure form):
  *   - `earliestRoundWithCompleteAppActivity`: `max(app.earliest_ingested,
  *     extra.earliest_ingested) + 1`, gated on
  *     `min(app.last_archived, extra.last_archived)` having reached it.
  *     None if either side is None.
  *   - `latestRoundWithCompleteAppActivity`:
  *     `min(app.last_archived, extra.last_archived)`, gated on the same
  *     non-empty-range check as `earliestRoundWithCompleteAppActivity`.
  *     None if either side is None.
  *   - `ingestionStatusForRound`: `CannotProvide` if either side is
  *     `CannotProvide` (caller should delegate to BFT); else `Undetermined`.
  *   - `startedIngestingAt`: the earlier of the two start times when both
  *     are available; the single non-None value otherwise.
  */
class DbActivityRecordMetaStore(
    storage: DbStorage,
    updateHistory: UpdateHistory,
    extraActivityRecordStore: DbExtraActivityRecordStore,
    val ingestionVersions: DbActivityRecordMetaStore.IngestionVersions,
    isFirstSv: Boolean,
    override protected val loggerFactory: NamedLoggerFactory,
)(implicit ec: ExecutionContext)
    extends ActivityRecordMetaStore
    with NamedLogging
    with org.lfdecentralizedtrust.splice.store.db.AcsJdbcTypes
    with org.lfdecentralizedtrust.splice.store.db.AcsQueries
    with FlagCloseable
    with HasCloseContext {

  val profile: slick.jdbc.JdbcProfile = PostgresProfile

  override protected def timeouts = new ProcessingTimeout

  import DbActivityRecordMetaStore.*

  private[store] object Tables {
    val appActivityRecordMeta = "app_activity_record_meta"
    val extraActivityRecordMeta = "extra_app_activity_record_meta"
  }

  private def historyId = updateHistory.historyId
  private def extraStoreId = extraActivityRecordStore.storeId

  private implicit val getResultAppActivityRecordMeta: GetResult[AppActivityRecordMetaT] =
    GetResult { prs =>
      AppActivityRecordMetaT(
        historyId = prs.<<[Long],
        codeVersion = prs.<<[Int],
        userVersion = prs.<<[Int],
        startedIngestingAt = prs.<<[Long],
        earliestIngestedRound = prs.<<[Long],
        lastArchivedRound = prs.<<[Option[Long]],
      )
    }

  private implicit val getResultExtraActivityRecordMeta: GetResult[ExtraActivityRecordMetaT] =
    GetResult { prs =>
      ExtraActivityRecordMetaT(
        storeId = prs.<<[Int],
        startedIngestingAt = prs.<<[Long],
        earliestIngestedRound = prs.<<[Long],
        lastArchivedRound = prs.<<[Option[Long]],
      )
    }

  // ============ Public combine overrides ============

  override def startedIngestingAt(implicit tc: TraceContext): Future[Option[Long]] =
    appStartedIngestingAt
      .zip(
        cachedStartedIngestingAt(
          extraStartedIngestingAtRef,
          lookupExtraActivityRecordMeta().map(_.map(_.startedIngestingAt)),
        )
      )
      .map {
        case (Some(a), Some(e)) => Some(math.min(a, e))
        case (someA, None) => someA
        case (None, someE) => someE
      }

  override def earliestRoundWithCompleteAppActivity()(implicit
      tc: TraceContext
  ): Future[Option[Long]] =
    combinedMeta().map(_.earliestComplete)

  override def latestRoundWithCompleteAppActivity()(implicit
      tc: TraceContext
  ): Future[Option[Long]] =
    combinedMeta().map(_.latestComplete)

  override def ingestionStatusForRound(roundNumber: Long)(implicit
      tc: TraceContext
  ): Future[RoundIngestionStatus] =
    combinedMeta().map(_.ingestionStatus(isFirstSv, roundNumber))

  // ============ Combined meta reader ============

  /** Read all four `(earliest_ingested, last_archived)` values in one SQL
    * so both sides share a per-statement snapshot. Splitting into separate
    * queries can give the two sides different meta states.
    */
  private[store] def combinedMeta()(implicit
      tc: TraceContext
  ): Future[CombinedMeta] = {
    val codeVersion = ingestionVersions.code
    val userVersion = ingestionVersions.user
    runQuerySingle(
      sql"""with app_meta as (
              select earliest_ingested_round, last_archived_round
              from #${Tables.appActivityRecordMeta}
              where history_id = $historyId
                and activity_ingestion_code_version = $codeVersion
                and activity_ingestion_user_version = $userVersion
            ), extra_meta as (
              select earliest_ingested_round, last_archived_round
              from #${Tables.extraActivityRecordMeta}
              where store_id = $extraStoreId
            )
            select
              (select earliest_ingested_round from app_meta),
              (select last_archived_round   from app_meta),
              (select earliest_ingested_round from extra_meta),
              (select last_archived_round   from extra_meta)
         """.as[(Option[Long], Option[Long], Option[Long], Option[Long])].headOption,
      "activityRecordMeta.combinedMeta",
    ).map(
      _.map { case (appEi, appLa, extraEi, extraLa) =>
        CombinedMeta(appEi, appLa, extraEi, extraLa)
      }.getOrElse(CombinedMeta.Empty)
    )
  }

  // ============ App-side meta ============

  def appStartedIngestingAt(implicit tc: TraceContext): Future[Option[Long]] =
    cachedStartedIngestingAt(
      appStartedIngestingAtRef,
      lookupAppActivityRecordMeta(ingestionVersions.code, ingestionVersions.user)
        .map(_.map(_.startedIngestingAt)),
    )

  def ensureAppMetaDBIO(
      ingestionStart: (Long, Long),
      lastArchivedRoundO: Option[Long] = None,
      exitOnDowngrade: Boolean = true,
  )(implicit tc: TraceContext): DBIO[MetaCheckResult] =
    ensureAppMetaDBIOImpl(ingestionStart, lastArchivedRoundO, exitOnDowngrade)

  /** Post-commit hook for `ensureAppMetaDBIO`. Setting the "checked"
    * flag from inside the DBIO would persist across `storage.update_`
    * retries after rollback, short-circuiting later calls past the
    * insert and leaving the meta row permanently unwritten. Call this
    * from the caller's `Future.map` after `storage.queryAndUpdate(...)`
    * resolves. Idempotent.
    */
  def markAppMetaCheckedIfPositive(result: MetaCheckResult): Unit = result match {
    case InsertMeta | Resume => appMetaChecked.set(true)
    case _: DowngradeDetected => ()
  }

  def updateAppLastArchivedRoundDBIO(round: Long) = {
    val codeVersion = ingestionVersions.code
    val userVersion = ingestionVersions.user
    sql"""update #${Tables.appActivityRecordMeta}
          set last_archived_round = $round,
              last_updated_at = now()
          where history_id = $historyId
            and activity_ingestion_code_version = $codeVersion
            and activity_ingestion_user_version = $userVersion
       """.asUpdate
  }

  /** Seed the app-side meta row under the store's configured
    * `ingestionVersions`. Tests that need to seed under a different
    * `(code, user)` (e.g. to exercise version-handling branches) should
    * call `insertStaleAppActivityRecordMetaForTesting` instead.
    */
  @VisibleForTesting
  def insertAppActivityRecordMetaForTesting(
      startedIngestingAt: Long,
      earliestIngestedRound: Long,
      lastArchivedRound: Option[Long],
  )(implicit tc: TraceContext): Future[Unit] =
    insertStaleAppActivityRecordMetaForTesting(
      ingestionVersions.code,
      ingestionVersions.user,
      startedIngestingAt,
      earliestIngestedRound,
      lastArchivedRound,
    )

  /** Seed an app-side meta row under an arbitrary `(code, user)` —
    * only for tests that intentionally exercise version-mismatch paths.
    */
  @VisibleForTesting
  def insertStaleAppActivityRecordMetaForTesting(
      codeVersion: Int,
      userVersion: Int,
      startedIngestingAt: Long,
      earliestIngestedRound: Long,
      lastArchivedRound: Option[Long],
  )(implicit tc: TraceContext): Future[Unit] =
    futureUnlessShutdownToFuture(
      storage.update_(
        insertAppMetaDBIO(
          codeVersion,
          userVersion,
          startedIngestingAt,
          earliestIngestedRound,
          lastArchivedRound,
        ),
        "appActivity.insertAppActivityRecordMeta",
      )
    )

  private[store] def lookupAppActivityRecordMeta(codeVersion: Int, userVersion: Int)(implicit
      tc: TraceContext
  ): Future[Option[AppActivityRecordMetaT]] =
    runQuerySingle(
      sql"""select history_id, activity_ingestion_code_version,
                   activity_ingestion_user_version, started_ingesting_at,
                   earliest_ingested_round, last_archived_round
            from #${Tables.appActivityRecordMeta}
            where history_id = $historyId
              and activity_ingestion_code_version = $codeVersion
              and activity_ingestion_user_version = $userVersion
      """.as[AppActivityRecordMetaT].headOption,
      "appActivity.lookupAppActivityRecordMeta",
    )

  private[store] def appAssertCompleteActivity(roundNumber: Long)(implicit
      tc: TraceContext
  ): Future[Unit] =
    lookupAppActivityRecordMeta(ingestionVersions.code, ingestionVersions.user).map { metaO =>
      val earliestO = metaO.map(_.earliestIngestedRound)
      val lastArchivedO = metaO.flatMap(_.lastArchivedRound)
      (earliestO, lastArchivedO) match {
        case (Some(earliest), Some(lastArchived))
            if roundNumber > earliest && roundNumber <= lastArchived =>
          ()
        case _ =>
          throw Status.FAILED_PRECONDITION
            .withDescription(
              s"Incomplete app activity for round $roundNumber: we require " +
                s"earliest_ingested_round < round <= last_archived_round, but " +
                s"earliest_ingested_round=$earliestO, last_archived_round=$lastArchivedO"
            )
            .asRuntimeException()
      }
    }

  private val appStartedIngestingAtRef = new AtomicReference[Option[Long]](None)
  private val appMetaChecked = new AtomicBoolean(false)

  // ============ Extra-side meta ============

  /** Idempotent insert-if-absent for the extra-side meta row. One row
    * per `store_id`; no version check, so the result is always
    * `InsertMeta` (this call wrote the row) or `Resume` (row already
    * present) — never `DowngradeDetected`.
    *
    * Short-circuits via `extraMetaChecked` on subsequent calls so this
    * runs the insert at most once per process lifetime (plus retries
    * triggered by rollback — see `markExtraMetaCheckedIfPositive`).
    */
  def ensureExtraMetaDBIO(
      ingestionStart: (Long, Long),
      lastArchivedRoundO: Option[Long] = None,
  )(implicit tc: TraceContext): DBIO[MetaCheckResult] = {
    val (firstRecordTimeMicros, earliestRound) = ingestionStart
    if (extraMetaChecked.get()) DBIO.successful(Resume)
    else {
      insertExtraMetaDBIO(firstRecordTimeMicros, earliestRound, lastArchivedRoundO)
        .map { inserted =>
          if (inserted > 0) {
            logger.info("Extra activity ingestion inserted new meta row.")
            InsertMeta: MetaCheckResult
          } else {
            logger.info("Extra activity ingestion resumed with existing meta row.")
            Resume: MetaCheckResult
          }
        }
    }
  }

  /** Post-commit hook for `ensureExtraMetaDBIO`. Same contract and
    * rationale as `markAppMetaCheckedIfPositive`. Idempotent.
    */
  def markExtraMetaCheckedIfPositive(result: MetaCheckResult): Unit = result match {
    case InsertMeta | Resume => extraMetaChecked.set(true)
    case _: DowngradeDetected => ()
  }

  def updateExtraLastArchivedRoundDBIO(round: Long) =
    sql"""update #${Tables.extraActivityRecordMeta}
          set last_archived_round = $round,
              last_updated_at = now()
          where store_id = $extraStoreId
       """.asUpdate

  @VisibleForTesting
  def insertExtraActivityRecordMetaForTesting(
      startedIngestingAt: Long,
      earliestIngestedRound: Long,
      lastArchivedRound: Option[Long],
  )(implicit tc: TraceContext): Future[Unit] =
    futureUnlessShutdownToFuture(
      storage.update_(
        insertExtraMetaDBIO(startedIngestingAt, earliestIngestedRound, lastArchivedRound),
        "extraActivity.insertExtraActivityRecordMeta",
      )
    )

  @VisibleForTesting
  def bumpExtraLastArchivedRoundForTesting(round: Long)(implicit
      tc: TraceContext
  ): Future[Unit] =
    futureUnlessShutdownToFuture(
      storage.update_(
        updateExtraLastArchivedRoundDBIO(round),
        "extraActivity.updateLastArchivedRound",
      )
    )

  private[store] def lookupExtraActivityRecordMeta()(implicit
      tc: TraceContext
  ): Future[Option[ExtraActivityRecordMetaT]] =
    runQuerySingle(
      sql"""select store_id, started_ingesting_at,
                   earliest_ingested_round, last_archived_round
            from #${Tables.extraActivityRecordMeta}
            where store_id = $extraStoreId
      """.as[ExtraActivityRecordMetaT].headOption,
      "extraActivity.lookupExtraActivityRecordMeta",
    )

  private val extraStartedIngestingAtRef = new AtomicReference[Option[Long]](None)
  private val extraMetaChecked = new AtomicBoolean(false)

  // ============ Shared helpers ============

  /** Cache-when-non-None helper for `started_ingesting_at`: once `lookup`
    * observes a Some, the cached value is returned without further lookups
    * (the column is monotonic-set-once). Cache is instance-scoped; never
    * reuse a store across a DB reset.
    */
  private def cachedStartedIngestingAt(
      cache: AtomicReference[Option[Long]],
      lookup: => Future[Option[Long]],
  ): Future[Option[Long]] =
    cache.get() match {
      case some @ Some(_) => Future.successful(some)
      case None =>
        lookup.map { tsO =>
          tsO.foreach(ts => cache.compareAndSet(None, Some(ts)))
          tsO
        }
    }

  private def insertAppMetaDBIO(
      codeVersion: Int,
      userVersion: Int,
      startedIngestingAt: Long,
      earliestIngestedRound: Long,
      lastArchivedRound: Option[Long],
  ) =
    sql"""insert into #${Tables.appActivityRecordMeta}
            (history_id, activity_ingestion_code_version,
             activity_ingestion_user_version, started_ingesting_at,
             earliest_ingested_round, last_archived_round)
          values ($historyId, $codeVersion, $userVersion, $startedIngestingAt,
                  $earliestIngestedRound, $lastArchivedRound)
          ON CONFLICT DO NOTHING
    """.asUpdate

  /** Extra-side meta insert (keyed by `store_id`, idempotent via
    * `ON CONFLICT DO NOTHING`). Returns the row-count — 1 on insert, 0
    * on existing row.
    */
  private def insertExtraMetaDBIO(
      startedIngestingAt: Long,
      earliestIngestedRound: Long,
      lastArchivedRound: Option[Long],
  ) =
    sql"""insert into #${Tables.extraActivityRecordMeta}
            (store_id, started_ingesting_at,
             earliest_ingested_round, last_archived_round)
          values ($extraStoreId, $startedIngestingAt,
                  $earliestIngestedRound, $lastArchivedRound)
          ON CONFLICT DO NOTHING
    """.asUpdate

  /** App-side ensure: version-check + insert; on downgrade,
    * `sys.exit(1)` when `exitOnDowngrade = true`, else return the result.
    *
    * Short-circuits via `appMetaChecked` on subsequent calls so this
    * runs the version-check SELECT at most once per process lifetime
    * (plus retries triggered by rollback — see
    * `markAppMetaCheckedIfPositive`).
    */
  private def ensureAppMetaDBIOImpl(
      ingestionStart: (Long, Long),
      lastArchivedRoundO: Option[Long],
      exitOnDowngrade: Boolean,
  )(implicit tc: TraceContext): DBIO[MetaCheckResult] = {
    val codeVersion = ingestionVersions.code
    val userVersion = ingestionVersions.user
    val (firstRecordTimeMicros, earliestRound) = ingestionStart
    val logPrefix = "App activity ingestion"
    if (appMetaChecked.get()) DBIO.successful(Resume)
    else {
      for {
        maxVersions <-
          sql"""select max(activity_ingestion_code_version),
                       max(activity_ingestion_user_version)
                from #${Tables.appActivityRecordMeta}
                where history_id = $historyId
              """
            .as[(Option[Int], Option[Int])]
            .headOption
            .map(_.flatMap {
              case (Some(c), Some(u)) => Some((c, u))
              case _ => None
            })
        result <- checkMetaVersions(maxVersions, codeVersion, userVersion) match {
          case InsertMeta =>
            insertAppMetaDBIO(
              codeVersion,
              userVersion,
              firstRecordTimeMicros,
              earliestRound,
              lastArchivedRoundO,
            ).map { inserted =>
              if (inserted > 0) {
                logger.info(
                  s"$logPrefix inserted new meta row for " +
                    s"codeVersion=$codeVersion, userVersion=$userVersion."
                )
                InsertMeta: MetaCheckResult
              } else {
                logger.info(
                  s"$logPrefix resumed with existing meta row for " +
                    s"codeVersion=$codeVersion, userVersion=$userVersion (ON CONFLICT no-op)."
                )
                Resume: MetaCheckResult
              }
            }
          case Resume =>
            logger.info(
              s"$logPrefix resumed with existing meta row for " +
                s"codeVersion=$codeVersion, userVersion=$userVersion."
            )
            DBIO.successful(Resume: MetaCheckResult)
          case d: DowngradeDetected =>
            logger.error(
              s"$logPrefix version downgrade detected: " +
                s"running=(${d.runningCode},${d.runningUser}), stored=(${d.storedCode},${d.storedUser}). " +
                s"Make sure you did not accidentally remove or downgrade the 'activity-ingestion-user-version' field" +
                s"in the scan app config. Shutting down to prevent data corruption."
            )
            if (exitOnDowngrade) {
              sys.exit(1)
            } else {
              DBIO.successful(d: MetaCheckResult)
            }
        }
      } yield result
    }
  }

  private def runQuerySingle[T](
      action: DBIOAction[Option[T], NoStream, Effect.Read],
      operationName: String,
  )(implicit tc: TraceContext): Future[Option[T]] =
    futureUnlessShutdownToFuture(storage.querySingle(action, operationName).value)
}
