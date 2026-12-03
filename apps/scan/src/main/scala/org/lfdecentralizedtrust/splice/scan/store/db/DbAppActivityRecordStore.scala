// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.store.db

import com.digitalasset.nonempty.NonEmpty
import org.lfdecentralizedtrust.splice.store.UpdateHistory
import org.lfdecentralizedtrust.splice.util.FutureUnlessShutdownUtil.futureUnlessShutdownToFuture
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.logging.{NamedLoggerFactory, NamedLogging}
import com.digitalasset.canton.resource.DbStorage
import com.digitalasset.canton.resource.DbStorage.Implicits.BuilderChain.*
import com.digitalasset.canton.tracing.TraceContext
import com.digitalasset.canton.lifecycle.*
import com.digitalasset.canton.config.ProcessingTimeout
import com.google.common.annotations.VisibleForTesting
import slick.jdbc.{GetResult, PostgresProfile}
import slick.jdbc.canton.ActionBasedSQLInterpolation.Implicits.actionBasedSQLInterpolationCanton
import slick.dbio.DBIO

import org.lfdecentralizedtrust.splice.scan.store.db.DbActivityRecordMetaStore.MetaCheckResult

import scala.concurrent.{ExecutionContext, Future}

object DbAppActivityRecordStore {

  /** App activity record for a given verdict.
    *
    * @param verdictRowId the row_id of the parent verdict in scan_verdict_store
    * @param roundNumber the mining round that was open at this record_time
    * @param appProviderParties app providers for which app activity should be recorded
    * @param appActivityWeights activity weight (in bytes of traffic) for each app provider,
    *                           in one-to-one correspondence with appProviderParties
    * @param submittingAppProvider the featured app that submitted the transaction, if any
    * @param assetActivityProviderParties featured asset providers for which asset activity should be recorded
    * @param assetActivityWeights asset activity weight (in bytes of traffic) for each asset provider,
    *                             in one-to-one correspondence with assetActivityProviderParties
    */
  final case class AppAndAssetActivityRecordT(
      verdictRowId: Long,
      roundNumber: Long,
      appProviderParties: Seq[String],
      appActivityWeights: Seq[Long],
      submittingAppProvider: Option[String] = None,
      assetActivityProviderParties: Seq[String] = Seq.empty,
      assetActivityWeights: Seq[Long] = Seq.empty,
  )

  val DUMMY_VERDICT_ROW_ID: Long = -123456789L

  val AppActivityRecordMetaTable: String = "app_activity_record_meta"
}

class DbAppActivityRecordStore(
    storage: DbStorage,
    updateHistory: UpdateHistory,
    val metaStore: DbActivityRecordMetaStore,
    isFirstSv: Boolean,
    initialRound: Long,
    override protected val loggerFactory: NamedLoggerFactory,
)(implicit
    ec: ExecutionContext
) extends NamedLogging
    with org.lfdecentralizedtrust.splice.store.db.AcsJdbcTypes
    with FlagCloseable
    with HasCloseContext
    with org.lfdecentralizedtrust.splice.store.db.AcsQueries { self =>

  private implicit val dbProfile: DbStorage.Profile = storage.profile
  val profile: slick.jdbc.JdbcProfile = PostgresProfile

  override protected def timeouts = new ProcessingTimeout

  object Tables {
    val appActivityRecords = "app_activity_record_store"
  }

  private def historyId = updateHistory.historyId

  type AppAndAssetActivityRecordT = DbAppActivityRecordStore.AppAndAssetActivityRecordT

  private implicit val getResultAppActivityRecord: GetResult[AppAndAssetActivityRecordT] =
    GetResult { prs =>
      DbAppActivityRecordStore.AppAndAssetActivityRecordT(
        verdictRowId = prs.<<[Long],
        roundNumber = prs.<<[Long],
        appProviderParties = stringArrayGetResult(prs).toSeq,
        appActivityWeights = longArrayGetResult(prs).toSeq,
        submittingAppProvider = prs.<<[Option[String]],
        assetActivityProviderParties = stringSeqGetResult(prs),
        assetActivityWeights = longSeqGetResult(prs),
      )
    }

  @VisibleForTesting
  def getRecordByVerdictRowIdForTesting(verdictRowId: Long)(implicit
      tc: TraceContext
  ): Future[Option[AppAndAssetActivityRecordT]] =
    futureUnlessShutdownToFuture(
      storage
        .querySingle(
          sql"""
          select verdict_row_id, round_number, app_provider_parties, app_activity_weights,
                 submitting_app_provider, asset_activity_provider_parties, asset_activity_weights
          from #${Tables.appActivityRecords}
          where history_id = $historyId and verdict_row_id = $verdictRowId
          limit 1
        """.as[AppAndAssetActivityRecordT].headOption,
          "appActivity.getRecordByVerdictRowIdForTesting",
        )
        .value
    )

  def getRecordsByVerdictRowIds(
      verdictRowIds: Seq[Long]
  )(implicit tc: TraceContext): Future[Map[Long, AppAndAssetActivityRecordT]] =
    NonEmpty.from(verdictRowIds) match {
      case None => Future.successful(Map.empty)
      case Some(verdictRowIds) =>
        metaStore.appStartedIngestingAt.flatMap {
          case None => Future.successful(Map.empty)
          case Some(_) =>
            storage
              .query(
                (sql"""
                select verdict_row_id, round_number, app_provider_parties, app_activity_weights,
                       submitting_app_provider, asset_activity_provider_parties, asset_activity_weights
                from #${Tables.appActivityRecords}
                where history_id = $historyId and """ ++ DbStorage
                  .toInClause("verdict_row_id", verdictRowIds))
                  .as[AppAndAssetActivityRecordT],
                "appActivity.getRecordsByVerdictRowIds",
              )
              .map(rows => rows.map(r => r.verdictRowId -> r).toMap)
        }
    }

  private def batchInsertAppActivityRecords(items: Seq[AppAndAssetActivityRecordT]) =
    if (items.isEmpty) DBIO.successful(0)
    else {
      val values = sqlCommaSeparated(
        items.map { row =>
          sql"""($historyId, ${row.verdictRowId},
                ${row.roundNumber}, ${row.appProviderParties}, ${row.appActivityWeights},
                ${row.submittingAppProvider},
                ${row.assetActivityProviderParties}, ${row.assetActivityWeights})"""
        }
      )
      (sql"""
        insert into #${Tables.appActivityRecords}(
          history_id, verdict_row_id, round_number, app_provider_parties, app_activity_weights,
          submitting_app_provider, asset_activity_provider_parties, asset_activity_weights
        ) values """ ++ values ++ sql" ON CONFLICT DO NOTHING").asUpdate
    }

  /** Insert activity records and ensure the meta row exists.
    * Creates the meta row when enough information is available to
    * determine which rounds have complete activity, even when no
    * activity records exist (e.g., no featured app providers),
    * but only if traffic-summaries could be obtained for this batch.
    * On a fresh firstSV with no archived rounds, bootstraps round 0
    * as complete.
    *
    * Yields `Some(result)` when the meta ensure actually ran, so the
    * caller can flip the post-commit memoization flag via
    * `metaStore.markAppMetaCheckedIfPositive`. Yields `None` when the
    * ensure was skipped (missing traffic summaries, no earliest round)
    * so the caller does not mark checked for a batch that didn't
    * attempt the insert.
    */
  def insertAppActivityRecordsDBIO(
      items: Seq[AppAndAssetActivityRecordT],
      firstRecordTime: CantonTimestamp,
      hasTrafficSummaries: Boolean,
      firstActiveRoundO: Option[Long] = None,
      lastArchivedRoundO: Option[Long] = None,
  )(implicit tc: TraceContext): DBIO[Option[MetaCheckResult]] = {
    import DbActivityRecordMetaStore.Resume

    val insertRecords =
      if (items.isEmpty) DBIO.successful(())
      else
        batchInsertAppActivityRecords(items).map { _ =>
          logger.info(s"Inserted ${items.size} app activity records.")
        }

    val earliestRound = if (isFirstSv) Some(initialRound - 1) else firstActiveRoundO
    val lastArchived = lastArchivedRoundO.orElse(if (isFirstSv) Some(initialRound) else None)

    for {
      _ <- insertRecords
      ensureResultO <- earliestRound match {
        case Some(earliest) if hasTrafficSummaries =>
          metaStore.ensureAppMetaDBIO((firstRecordTime, earliest), lastArchived).map(Some(_))
        case _ => DBIO.successful(None)
      }
      _ <- (ensureResultO, lastArchivedRoundO) match {
        case (Some(Resume), Some(round)) => metaStore.updateAppLastArchivedRoundDBIO(round)
        case _ => DBIO.successful(0)
      }
    } yield ensureResultO
  }

  @VisibleForTesting
  def insertAppActivityRecordsForTesting(
      items: Seq[AppAndAssetActivityRecordT]
  )(implicit tc: TraceContext): Future[Unit] = {
    import profile.api.jdbcActionExtensionMethods

    if (items.isEmpty) Future.unit
    else {
      futureUnlessShutdownToFuture(
        storage
          .queryAndUpdate(
            batchInsertAppActivityRecords(items).map(_ => ()).transactionally,
            "appActivity.insertAppActivityRecords.batch",
          )
      )
    }
  }

}
