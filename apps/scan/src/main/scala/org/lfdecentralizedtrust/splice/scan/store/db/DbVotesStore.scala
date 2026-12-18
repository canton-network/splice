// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.scan.store.db

import cats.data.NonEmptyList
import cats.syntax.either.*
import com.daml.ledger.javaapi.data.{ExercisedEvent, Transaction, Value as JavaValue}
import com.daml.metrics.api.MetricsContext
import com.digitalasset.canton.config.CantonRequireTypes.{String2066, String256M}
import com.digitalasset.canton.discard.Implicits.DiscardOps
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.lifecycle.CloseContext
import com.digitalasset.canton.logging.pretty.Pretty
import com.digitalasset.canton.logging.{ErrorLoggingContext, NamedLoggerFactory, NamedLogging}
import com.digitalasset.canton.resource.DbStorage
import com.digitalasset.canton.resource.DbStorage.Implicits.BuilderChain.*
import com.digitalasset.canton.resource.DbStorage.SQLActionBuilderChain
import com.digitalasset.canton.tracing.TraceContext
import io.grpc.Status
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.actionrequiringconfirmation.{
  ARC_AmuletRules,
  ARC_AnsEntryContext,
  ARC_DsoRules,
  ExtActionRequiringConformation,
}
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.voterequestoutcome.VRO_Expired
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.{
  ActionRequiringConfirmation,
  DsoRules,
  DsoRules_CloseVoteRequestResult,
  Reason,
  VoteRequest,
}
import org.lfdecentralizedtrust.splice.store.db.{AcsJdbcTypes, DbKeyValueStore}
import org.lfdecentralizedtrust.splice.store.db.TxLogQueries.TxLogStoreId
import org.lfdecentralizedtrust.splice.scan.metrics.VotesStoreConversionMetrics
import org.lfdecentralizedtrust.splice.scan.store.ScanKeyValueProvider
import org.lfdecentralizedtrust.splice.scan.store.votesbackfilling.VotesBackfillingStore
import org.lfdecentralizedtrust.splice.store.events.DsoRulesCloseVoteRequest
import org.lfdecentralizedtrust.splice.store.*
import org.lfdecentralizedtrust.splice.util.FutureUnlessShutdownUtil.futureUnlessShutdownToFuture
import org.lfdecentralizedtrust.splice.util.{Trees, ValueJsonCodecProtobuf, ValueJsonCodecTranscode}
import slick.dbio.DBIO
import slick.jdbc.canton.ActionBasedSQLInterpolation.Implicits.actionBasedSQLInterpolationCanton
import slick.jdbc.{GetResult, JdbcProfile, PostgresProfile}
import slick.jdbc.canton.SQLActionBuilder

import scala.concurrent.{ExecutionContext, Future, Promise}
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Base64
import scala.util.{Failure, Success, Try}
import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*

/** Historical vote results (exercised DsoRules_CloseVoteRequest choices).
  *
  * Owns table `votes_store_results`, and the keys `votes_store_first_ingested_record_time_<storeId>`,
  * `votes_store_backfill_cursor_<storeId>` and `votes_store_backfill_complete_<storeId>` in the
  * key value store.
  */
class DbVotesStore private (
    storage: DbStorage,
    val storeId: Int,
    kvStore: DbKeyValueStore,
    conversionMetrics: VotesStoreConversionMetrics,
    override val initialized: Future[Unit],
    override protected val loggerFactory: NamedLoggerFactory,
)(implicit ec: ExecutionContext, closeContext: CloseContext)
    extends AcsJdbcTypes
    with HistoricalVotesStore
    with VotesBackfillingStore
    with LimitHelpers
    with NamedLogging {

  import DbVotesStore.*

  override val profile: JdbcProfile = PostgresProfile

  // Sort key: the effective date, or completedAt for rejected/expired votes that have none.
  private val sortKey = "coalesce(vote_effective_at, vote_completed_at)"

  /** The record time of the first transaction that the ingestion of this store has seen.
    * Vote results from before that time have to be backfilled.
    */
  override def getFirstIngestedRecordTime()(implicit
      tc: TraceContext
  ): Future[Option[CantonTimestamp]] = {
    import org.lfdecentralizedtrust.splice.store.KeyValueStore.timestampCodec
    kvStore
      .readValueAndLogOnDecodingFailure[CantonTimestamp](firstIngestedRecordTimeKey(storeId))
      .value
  }

  /** Where [[VotesStoreBackfilling]] should resume from, or `None` if it has not started yet. */
  override def getBackfillingCursor()(implicit
      tc: TraceContext
  ): Future[Option[VotesBackfillCursor]] = {
    import ScanKeyValueProvider.votesBackfillCursorCodec
    kvStore
      .readValueAndLogOnDecodingFailure[VotesBackfillCursor](backfillCursorKey(storeId))
      .value
  }

  override def isBackfillingComplete()(implicit tc: TraceContext): Future[Boolean] =
    kvStore
      .readValueAndLogOnDecodingFailure[Boolean](backfillCompleteKey(storeId))
      .value
      .map(_.getOrElse(false))

  override def markBackfillingComplete()(implicit tc: TraceContext): Future[Unit] =
    kvStore.setValue(backfillCompleteKey(storeId), true).map { _ =>
      logger.info("DbVotesStore backfilling is complete")
    }

  /** Whether no rows are left that have not been converted yet, see [[VotesStoreTranscodeTrigger]].
    * This app version never writes such rows, so once this is true, it stays true.
    * Rows that failed to convert may remain.
    */
  def isTranscodingComplete()(implicit tc: TraceContext): Future[Boolean] =
    kvStore
      .readValueAndLogOnDecodingFailure[Boolean](transcodingCompleteKey(storeId))
      .value
      .map(_.getOrElse(false))

  def markTranscodingComplete()(implicit tc: TraceContext): Future[Unit] =
    kvStore.setValue(transcodingCompleteKey(storeId), true).map { _ =>
      logger.info("DbVotesStore: all vote results are in the JSON of the JSON Ledger API")
    }

  /** Up to `limit` rows that are not in [[ChoiceResultFormat.Transcode]], oldest first, to be converted by
    * [[convertResults]]: if `failed`, the ones that failed to convert before (their `error` is set),
    * otherwise the ones that have not been converted yet.
    */
  def listUnconvertedResults(failed: Boolean, limit: Int)(implicit
      tc: TraceContext
  ): Future[Seq[UnconvertedResult]] =
    storage.query(
      // No index supports this query: the table has one row per closed vote request,
      // so it stays small (thousands of rows) and is scanned and sorted in-memory.
      (sql"""select record_time, event_number, synchronizer_id, update_id, contract_id, choice_result,
                   choice_result_format
            from #$table
            where store_id = $storeId
              and choice_result_format <> ${ChoiceResultFormat.Transcode.dbValue}
              and """ ++ (if (failed) sql"error is not null" else sql"error is null") ++
        sql""" order by record_time, event_number
            limit $limit""").toActionBuilder
        .as[(Long, Int, String, String, Option[String], String, Int)]
        .map(_.map {
          case (recordTime, eventNumber, synchronizerId, updateId, contractId, json, format) =>
            UnconvertedResult(
              CantonTimestamp.assertFromLong(recordTime),
              eventNumber,
              synchronizerId,
              updateId,
              contractId,
              json,
              ChoiceResultFormat.tryFromDbValue(format),
            )
        }),
      "DbVotesStore.listUnconvertedResults",
    )

  /** Converts the given rows to [[ChoiceResultFormat.Transcode]], in one transaction:
    *  - [[ChoiceResultFormat.Codegen]]: the JSON is converted.
    *  - [[ChoiceResultFormat.LedgerApiValue]]: the value is decoded, and the row is written again like the
    *    ingestion writes it, including the columns derived from the result.
    * If that fails, the row keeps its payload. The failure is logged as an error, recorded in the `error`
    * column of the row, which marks it as failed, and counted in [[VotesStoreConversionMetrics.failedConversions]].
    * Only updates rows that are still in the format that was read, so it can run concurrently with
    * anything else that writes the table. Returns the number of rows that were converted, and that failed.
    */
  def convertResults(rows: Seq[UnconvertedResult])(implicit
      tc: TraceContext
  ): Future[(Int, Int)] = {
    import profile.api.jdbcActionExtensionMethods
    def wherePk(row: UnconvertedResult) =
      sql""" where store_id = $storeId
              and record_time = ${row.recordTime.toMicros}
              and event_number = ${row.eventNumber}
              and choice_result_format = ${row.format.dbValue}"""
    def update(row: UnconvertedResult, set: SQLActionBuilder) =
      (sql"update #$table set " ++ set ++ wherePk(row)).toActionBuilder.asUpdate
    def fail(row: UnconvertedResult, err: String) = {
      logger.error(
        s"Failed to convert the vote result in update ${row.updateId} at record time ${row.recordTime} " +
          s"with event number ${row.eventNumber} to the JSON of the JSON Ledger API, keeping it as it is: $err"
      )
      update(row, sql"error = ${err.take(MaxErrorLength)}")
    }
    val actions = rows.map { row =>
      row.format match {
        case ChoiceResultFormat.Codegen =>
          (for {
            _ <- Either.cond(
              !isPlaceholder(row.choiceResult),
              (),
              "An older app version could not decode the result, and only stored a placeholder",
            )
            json <- transcodeChoiceResult(row.choiceResult)
          } yield json) match {
            case Right(json) =>
              true -> update(
                row,
                sql"""choice_result = ${String256M.tryCreate(json)}::jsonb,
                      choice_result_format = ${ChoiceResultFormat.Transcode.dbValue}, error = null""",
              )
            case Left(err) => false -> fail(row, err)
          }
        case ChoiceResultFormat.LedgerApiValue =>
          (for {
            value <- decodeLedgerApiValue(row.choiceResult)
            result <- Try(DsoRules_CloseVoteRequestResult.valueDecoder().decode(value)).toEither
              .leftMap(e => s"Failed to decode the vote result: ${e.getMessage}")
            json <- encodeChoiceResult(value)
            contractId <- row.contractId.toRight("The row has no contract id")
          } yield toInsert(
            result,
            json,
            ChoiceResultFormat.Transcode,
            contractId,
            storeId,
            row.recordTime.toMicros,
            row.synchronizerId,
            row.updateId,
            row.eventNumber,
          )) match {
            case Right(insert) =>
              // Only inserts if the delete removed the row, i.e., if it was still in the format that was read
              true -> (sql"delete from #$table" ++ wherePk(row)).toActionBuilder.asUpdate.flatMap {
                case 0 => DBIO.successful(0)
                case _ => insert.action
              }
            case Left(err) => false -> fail(row, err)
          }
        case ChoiceResultFormat.Transcode =>
          throw new IllegalArgumentException(
            s"The vote result in update ${row.updateId} is already converted"
          )
      }
    }
    storage
      .queryAndUpdate(
        DBIO.sequence(actions.map(_._2)).transactionally,
        "DbVotesStore.convertResults",
      )
      .map { _ =>
        val failed = actions.count(!_._1)
        conversionMetrics.failedConversions.inc(failed.toLong)(MetricsContext.Empty)
        (actions.count(_._1), failed)
      }
  }

  /** Inserts vote results backfilled from a peer scan's `votes_store_results`, and persists
    * `cursor` in the same transaction, so that backfilling never inserts the same page twice.
    */
  override def insertPeerVoteResults(
      rows: Seq[PeerVoteResult],
      cursor: VotesBackfillCursor,
  )(implicit tc: TraceContext): Future[Unit] = {
    import ScanKeyValueProvider.votesBackfillCursorCodec
    import profile.api.jdbcActionExtensionMethods
    storage
      .queryAndUpdate(
        DBIO
          .seq(rows.map(_.toInsert(storeId).action)*)
          .andThen(kvStore.setValueAction(backfillCursorKey(storeId), cursor))
          .transactionally,
        "DbVotesStore.insertPeerVoteResults",
      )
      .map(_ => ())
  }

  /** Serves [[VotesStoreBackfilling]] running on a peer: a page of this store's own rows, strictly
    * before `before`, ordered backwards by `(record_time, event_number)`.
    *
    * Deliberately does not use `row_id`: it is a local identity column, not comparable across scans.
    */
  def listBackfillPage(
      before: VotesBackfillCursor,
      limit: PageLimit,
  )(implicit tc: TraceContext): Future[Seq[ServedVoteResult]] =
    storage.query(
      sql"""select record_time, synchronizer_id, update_id, event_number, contract_id, choice_result,
                   choice_result_format, error
            from #$table
            where store_id = $storeId
              and (record_time, event_number) < (${before.recordTime.toMicros}, ${before.eventNumber})
            order by record_time desc, event_number desc
            limit ${sqlLimit(limit)}""".as[ServedVoteResult],
      "DbVotesStore.listBackfillPage",
    )

  override def listVoteRequestResults(
      filters: VoteResultsFilters,
      limit: Limit,
      after: Option[Long],
  )(implicit tc: TraceContext): Future[ResultsPage[DsoRules_CloseVoteRequestResult]] =
    for {
      parsed <- Future.fromTry(Try(Filters.tryParse(filters)))
      // The page token of /v0/admin/sv/voteresults is a number, so this uses the row_id,
      // which is only used to look up the position in the sort order.
      rows <- queryVoteResults(
        "listVoteRequestResults",
        parsed,
        limit,
        after.map(a => sql"""(#$sortKey, record_time, event_number) <
          (select #$sortKey, record_time, event_number
           from #$table where store_id = $storeId and row_id = $a)"""),
      )
    } yield ResultsPage(
      rows.map(row =>
        row.result.choiceResultFormat match {
          // Not decodable with the codegen, the columns derived from it are placeholders as well
          case ChoiceResultFormat.LedgerApiValue =>
            placeholderResult(row.result.recordTime.toMicros)
          case _ => DsoRules_CloseVoteRequestResult.fromJson(row.result.choiceResult)
        }
      ),
      rows.lastOption.map(_.rowId),
    )

  /** Like [[listVoteRequestResults]], with the data that identifies each vote result,
    * and the JSON of each result as stored, without decoding it.
    *
    * Unlike the `row_id` of [[listVoteRequestResults]], the page token is derived from the data,
    * so it is the same on all scans, and stays valid if the table is rebuilt.
    */
  def listVoteResults(
      filters: Filters,
      limit: Limit,
      after: Option[VoteResultsPageToken],
  )(implicit tc: TraceContext): Future[VoteResultsPage] =
    queryVoteResults(
      "listVoteResults",
      filters,
      limit,
      after.map(a => sql"""(#$sortKey, record_time, event_number) <
        (${a.sortKey.toMicros}, ${a.recordTime.toMicros}, ${a.eventNumber})"""),
    ).map { rows =>
      VoteResultsPage(rows.map(_.result), rows.lastOption.map(_.pageToken))
    }

  private def queryVoteResults(
      operation: String,
      filters: Filters,
      limit: Limit,
      afterCond: Option[SQLActionBuilder],
  )(implicit tc: TraceContext): Future[Seq[VoteResultRow]] = {
    val where =
      and(filterConditions(storeId, filters) ++ afterCond.toList.map(toSQLActionBuilderChain))
    futureUnlessShutdownToFuture(
      storage.query(
        (sql"""select row_id, #$sortKey,
                   record_time, synchronizer_id, update_id, event_number, contract_id, choice_result,
                   choice_result_format, error
                 from #$table where """ ++ where ++
          sql" order by #$sortKey desc, record_time desc, event_number desc limit ${sqlLimit(limit)}").toActionBuilder
          .as[(Long, Long, ServedVoteResult)],
        s"DbVotesStore.$operation",
      )
    )
      .map(rows =>
        applyLimit(operation, limit, rows).map { case (rowId, sortKey, result) =>
          VoteResultRow(
            rowId,
            VoteResultsPageToken(
              CantonTimestamp.assertFromLong(sortKey),
              result.recordTime,
              result.eventNumber,
            ),
            result,
          )
        }
      )
  }

  override def countVoteRequestResults(filters: VoteResultsFilters)(implicit
      tc: TraceContext
  ): Future[Long] =
    Future.fromTry(Try(Filters.tryParse(filters))).flatMap(countVoteResults)

  def countVoteResults(filters: Filters)(implicit tc: TraceContext): Future[Long] =
    futureUnlessShutdownToFuture(
      storage.query(
        (sql"select count(*) from #$table where " ++ and(
          filterConditions(storeId, filters)
        )).toActionBuilder
          .as[Long]
          .head,
        "DbVotesStore.countVoteResults",
      )
    )

  private def and(conds: NonEmptyList[SQLActionBuilderChain]) =
    conds.reduceLeft((a, b) => (a ++ sql" and " ++ b).toActionBuilder)

  // No indexes support these filters: the table has one row per closed vote request,
  // so it stays small (thousands of rows) and is scanned. Only the sort order is index-backed.
  private def filterConditions(
      storeId: Int,
      f: Filters,
  ): NonEmptyList[SQLActionBuilderChain] = NonEmptyList(
    toSQLActionBuilderChain(sql"store_id = $storeId"),
    List(
      f.actionName.map(n => sql"vote_action_name like ${lengthLimited(s"%$n%")}"),
      f.accepted.map(a => sql"vote_accepted = $a"),
      f.requester.map(r => sql"vote_requester_name like ${lengthLimited(s"%$r%")}"),
      (f.effectiveFrom.map(_.toMicros), f.effectiveTo.map(_.toMicros)) match {
        case (Some(from), Some(to)) => Some(sql"vote_effective_at between $from and $to")
        case (Some(from), None) => Some(sql"vote_effective_at >= $from")
        case (None, Some(to)) => Some(sql"vote_effective_at <= $to")
        case (None, None) => None
      },
    ).flatten.map(toSQLActionBuilderChain),
  )

}

object DbVotesStore {

  /** The store id is the id of the TxLog store of the ACS store that ingests the votes
    * (see [[IngestionSink]]).
    */
  def apply(
      storeId: Int,
      storage: DbStorage,
      kvStore: DbKeyValueStore,
      conversionMetrics: VotesStoreConversionMetrics,
      initialized: Future[Unit],
      loggerFactory: NamedLoggerFactory,
  )(implicit ec: ExecutionContext, cc: CloseContext): DbVotesStore =
    new DbVotesStore(storage, storeId, kvStore, conversionMetrics, initialized, loggerFactory)

  /** The format of `choice_result`, see V089__votes_store_choice_result_format.sql. */
  sealed abstract class ChoiceResultFormat(val dbValue: Int) extends Product with Serializable
  object ChoiceResultFormat {

    /** The compact JSON of the Java codegen. Whether trailing optional fields without a value
      * are included depends on the version of the app that wrote it.
      */
    case object Codegen extends ChoiceResultFormat(0)

    /** The JSON of the JSON Ledger API, without trailing optional fields that have no value
      * ([[ValueJsonCodecTranscode]]). The same for all app versions, so all SVs store the same JSON.
      */
    case object Transcode extends ChoiceResultFormat(1)

    /** The protobuf JSON encoding of the Ledger API `Value` of the result, for a result that could not be
      * decoded or converted to [[Transcode]] when it was ingested. The columns derived from the result are
      * placeholders. Unlike the other formats, this encoding does not depend on the Daml model, so the result
      * is kept as the ledger served it until a version of the app can convert it.
      */
    case object LedgerApiValue extends ChoiceResultFormat(2)

    val all: Seq[ChoiceResultFormat] = Seq(Codegen, Transcode, LedgerApiValue)

    def tryFromDbValue(dbValue: Int): ChoiceResultFormat =
      all
        .find(_.dbValue == dbValue)
        .getOrElse(throw new IllegalStateException(s"Unknown choice_result_format $dbValue"))
  }

  /** Decodes a value in [[ChoiceResultFormat.LedgerApiValue]]. Encoding it, with
    * [[ValueJsonCodecProtobuf.serializeValue]], always succeeds.
    */
  def decodeLedgerApiValue(json: String): Either[String, JavaValue] =
    Try(ValueJsonCodecProtobuf.deserializeValue(json)).toEither
      .leftMap(e => s"Failed to decode the Ledger API value: ${e.getMessage}")

  /** Encodes a vote result in [[ChoiceResultFormat.Transcode]].
    *
    * Uses the identifier of the DsoRules of this app, not the one of the event: the result is converted
    * with the types of the latest bundled version of the package anyway, and the package of an old event
    * might not be bundled with the app.
    */
  def encodeChoiceResult(result: JavaValue): Either[String, String] =
    ValueJsonCodecTranscode.serializeChoiceResult(
      DsoRules.TEMPLATE_ID_WITH_PACKAGE_ID,
      None,
      DsoRules.CHOICE_DsoRules_CloseVoteRequest.name,
      result,
    )

  /** Converts the JSON of a vote result in any [[ChoiceResultFormat]] to [[ChoiceResultFormat.Transcode]]. */
  def transcodeChoiceResult(json: String): Either[String, String] =
    ValueJsonCodecTranscode
      .deserializeChoiceResult(
        DsoRules.TEMPLATE_ID_WITH_PACKAGE_ID,
        None,
        DsoRules.CHOICE_DsoRules_CloseVoteRequest.name,
        json,
      )
      .flatMap(encodeChoiceResult)

  /** Ingests the votes together with the ACS and the TxLog of the ACS store, using the id of
    * its TxLog store as the store id. Unlike the ACS, the TxLog store is not reset when the ACS is
    * (see `DbMultiDomainAcsStore.ingestionSink.initialize`), so ingested votes are never lost
    * or skipped.
    */
  class IngestionSink(
      storage: DbStorage,
      kvStore: DbKeyValueStore,
      resetToken: Option[String],
      conversionMetrics: VotesStoreConversionMetrics,
      override protected val loggerFactory: NamedLoggerFactory,
  )(implicit ec: ExecutionContext, cc: CloseContext)
      extends AdditionalIngestionSink
      with NamedLogging {

    @SuppressWarnings(Array("org.wartremover.warts.Var"))
    @volatile
    private var ingestionStateInitialized: Boolean = false

    private val initializedPromise = Promise[Unit]()

    /** Completes once a reset requested through the configuration has been applied, so that
      * [[org.lfdecentralizedtrust.splice.scan.store.votesbackfilling.VotesStoreBackfilling]]
      * does not read the state of the store before the reset clears it.
      */
    val initialized: Future[Unit] = initializedPromise.future

    override def initialize(
        txLogStoreId: TxLogStoreId
    )(implicit tc: TraceContext): Future[Unit] = {
      // A reset deletes the first ingested record time, which `prepareBatch` only writes while
      // this is false. Reset it whenever the ingestion starts, which is also when it is written.
      ingestionStateInitialized = false
      reset(storage, kvStore, TxLogStoreId.unwrap(txLogStoreId), loggerFactory)
        .resetIfRequested(resetToken)
        .map { _ => initializedPromise.trySuccess(()).discard }
    }

    override def prepareBatch(
        txLogStoreId: TxLogStoreId,
        transactions: NonEmptyList[Transaction],
    )(implicit
        tc: TraceContext
    ): Seq[PreparedIngestionAction] = {
      val storeId = TxLogStoreId.unwrap(txLogStoreId)
      val actions: List[InsertVoteResult] =
        transactions.toList.flatMap(parseTransaction(_, storeId))
      // Counted again if the batch is prepared again
      conversionMetrics.failedConversions.inc(
        actions.count(_.choiceResultFormat == ChoiceResultFormat.LedgerApiValue).toLong
      )(MetricsContext.Empty)
      if (ingestionStateInitialized) {
        actions
      } else {
        val firstRecordTime = CantonTimestamp.assertFromInstant(transactions.head.getRecordTime)
        (SetFirstIngestedRecordTime(
          kvStore,
          firstIngestedRecordTimeKey(storeId),
          firstRecordTime,
        ): PreparedIngestionAction) +: actions
      }
    }

    override def onTransactionCommitted(
        transactions: NonEmptyList[Transaction]
    )(implicit tc: TraceContext): Unit =
      // The actions from the previous `prepareBatch` have been committed, including
      // `SetFirstIngestedRecordTime`, so we can set the flag to avoid running it in the future.
      // `SetFirstIngestedRecordTime` itself does nothing if the value is already set, this is just
      // a best-effort optimization to avoid unnecessary database writes.
      ingestionStateInitialized = true
  }

  val table = "votes_store_results"
  // Data in the key value store is scoped to the instance of ScanKeyValueStore, i.e.,
  // all components in the scan app share a single key value store.
  // The store id is the id of the TxLog store. We include it in the key to avoid
  // making assumptions about it never changing.
  def firstIngestedRecordTimeKey(storeId: Int): String =
    s"votes_store_first_ingested_record_time_$storeId"
  def backfillCursorKey(storeId: Int): String =
    s"votes_store_backfill_cursor_$storeId"
  def backfillCompleteKey(storeId: Int): String =
    s"votes_store_backfill_complete_$storeId"
  def transcodingCompleteKey(storeId: Int): String =
    s"votes_store_transcoding_complete_$storeId"
  def resetTokenKey(storeId: Int): String =
    s"votes_store_reset_token_$storeId"

  /** Empties this store, see [[BackfilledStoreReset]]. */
  private[db] def reset(
      storage: DbStorage,
      kvStore: DbKeyValueStore,
      storeId: Int,
      loggerFactory: NamedLoggerFactory,
  )(implicit ec: ExecutionContext, cc: CloseContext): BackfilledStoreReset =
    new BackfilledStoreReset(
      storage,
      kvStore,
      storeName = "votes store",
      configKey = "votes-store-reset-token",
      tokenKey = resetTokenKey(storeId),
      stateKeys = Seq(
        firstIngestedRecordTimeKey(storeId),
        backfillCursorKey(storeId),
        backfillCompleteKey(storeId),
        transcodingCompleteKey(storeId),
      ),
      // Scoped to this store: several scan apps share one database in tests.
      deleteRows = sqlu"delete from #$table where store_id = $storeId",
      loggerFactory,
    )

  /** A row whose result is not in [[ChoiceResultFormat.Transcode]] (yet). */
  final case class UnconvertedResult(
      recordTime: CantonTimestamp,
      eventNumber: Int,
      synchronizerId: String,
      updateId: String,
      contractId: Option[String],
      choiceResult: String,
      format: ChoiceResultFormat,
  )

  /** Where [[VotesStoreBackfilling]] should resume: everything at `(recordTime, eventNumber)` or
    * later is already in `votes_store_results`; backfilling continues strictly before it.
    */
  final case class VotesBackfillCursor(recordTime: CantonTimestamp, eventNumber: Int)

  /** The position of a vote result in the order of [[DbVotesStore.listVoteResults]]:
    * its effective date (or completion date if it has none), record time and event number.
    * Served to API users as an opaque string.
    */
  final case class VoteResultsPageToken(
      sortKey: CantonTimestamp,
      recordTime: CantonTimestamp,
      eventNumber: Int,
  ) {
    def encodeToBase64: String =
      Base64.getUrlEncoder.encodeToString(
        io.circe.Json
          .obj(
            "effective_at" -> io.circe.Json.fromLong(sortKey.toMicros),
            "record_time" -> io.circe.Json.fromLong(recordTime.toMicros),
            "event_number" -> io.circe.Json.fromInt(eventNumber),
          )
          .noSpaces
          .getBytes(StandardCharsets.UTF_8)
      )
  }

  object VoteResultsPageToken {
    def tryDecodeFromBase64(token: String): VoteResultsPageToken =
      (for {
        json <- Try(new String(Base64.getUrlDecoder.decode(token), StandardCharsets.UTF_8)).toEither
        decoded <- io.circe.parser.decode(json)(decoder)
      } yield decoded).valueOr(err =>
        throw Status.INVALID_ARGUMENT
          .withDescription(s"Invalid page token: ${err.getMessage}")
          .asRuntimeException()
      )

    private val decoder: io.circe.Decoder[VoteResultsPageToken] = c =>
      for {
        sortKey <- c.downField("effective_at").as[Long]
        recordTime <- c.downField("record_time").as[Long]
        eventNumber <- c.downField("event_number").as[Int]
        token <- Either
          .catchNonFatal(
            VoteResultsPageToken(
              CantonTimestamp.assertFromLong(sortKey),
              CantonTimestamp.assertFromLong(recordTime),
              eventNumber,
            )
          )
          .leftMap(e => io.circe.DecodingFailure(e.getMessage, c.history))
      } yield token
  }

  /** Like [[VoteResultsFilters]], with the dates parsed. */
  final case class Filters(
      actionName: Option[String] = None,
      accepted: Option[Boolean] = None,
      requester: Option[String] = None,
      effectiveFrom: Option[CantonTimestamp] = None,
      effectiveTo: Option[CantonTimestamp] = None,
  )

  object Filters {

    /** Fails with INVALID_ARGUMENT (HTTP 400) if a date cannot be parsed. */
    def tryParse(filters: VoteResultsFilters): Filters =
      Filters(
        actionName = filters.actionName,
        accepted = filters.accepted,
        requester = filters.requester,
        effectiveFrom = filters.effectiveFrom.map(tryParseTimestamp("effective_from", _)),
        effectiveTo = filters.effectiveTo.map(tryParseTimestamp("effective_to", _)),
      )

    /** Fails with INVALID_ARGUMENT (HTTP 400) if the instant is out of range. */
    def tryTimestamp(field: String, instant: Instant): CantonTimestamp =
      CantonTimestamp
        .fromInstant(instant)
        .valueOr(_ =>
          throw Status.INVALID_ARGUMENT
            .withDescription(s"Invalid $field: $instant is out of range")
            .asRuntimeException()
        )

    private def tryParseTimestamp(field: String, s: String): CantonTimestamp =
      tryTimestamp(
        field,
        Try(Instant.parse(s)).getOrElse(
          throw Status.INVALID_ARGUMENT
            .withDescription(s"Invalid $field: '$s' is not an ISO-8601 instant")
            .asRuntimeException()
        ),
      )
  }

  final case class VoteResultsPage(
      resultsInPage: Seq[ServedVoteResult],
      nextPageToken: Option[VoteResultsPageToken],
  )

  private final case class VoteResultRow(
      rowId: Long,
      pageToken: VoteResultsPageToken,
      result: ServedVoteResult,
  )

  /** A vote result as served to a peer or to API users: what identifies it, and the JSON of its result as stored.
    * Everything else in `votes_store_results` is derived from the result by the receiver, see
    * [[PeerVoteResult]]. The JSON is passed on as stored, without decoding it.
    */
  final case class ServedVoteResult(
      recordTime: CantonTimestamp,
      synchronizerId: String,
      updateId: String,
      eventNumber: Int,
      // Only empty for rows that the migration adding the column could not fill, see #8157.
      contractId: Option[String],
      choiceResult: String,
      choiceResultFormat: ChoiceResultFormat,
      // Why the result could not be converted, if it is not in ChoiceResultFormat.Transcode
      error: Option[String],
  )

  implicit private val getResultServedVoteResult: GetResult[ServedVoteResult] = GetResult { prs =>
    import prs.*
    ServedVoteResult(
      recordTime = CantonTimestamp.ofEpochMicro(<<[Long]),
      synchronizerId = <<[String],
      updateId = <<[String],
      eventNumber = <<[Int],
      contractId = <<[Option[String]],
      choiceResult = <<[String],
      choiceResultFormat = ChoiceResultFormat.tryFromDbValue(<<[Int]),
      error = <<[Option[String]],
    )
  }

  /** A vote result backfilled from a peer scan or from the local update history. Like for the votes that are ingested, all columns
    * of `votes_store_results` are derived from the result.
    */
  final case class PeerVoteResult(
      recordTime: CantonTimestamp,
      synchronizerId: String,
      updateId: String,
      eventNumber: Int,
      contractId: String,
      result: DsoRules_CloseVoteRequestResult,
      // The result in ChoiceResultFormat.Transcode
      choiceResult: String,
  ) {
    def toInsert(storeId: Int): InsertVoteResult =
      DbVotesStore.toInsert(
        result,
        choiceResult,
        ChoiceResultFormat.Transcode,
        contractId,
        storeId,
        recordTime.toMicros,
        synchronizerId,
        updateId,
        eventNumber,
      )
  }

  /** A vote result as received from a peer scan, with the JSON of its result as the peer stored it.
    * BFT reads compare these, so that agreeing on a page does not depend on this app being able to
    * decode it.
    */
  final case class EncodedPeerVoteResult(
      recordTime: CantonTimestamp,
      synchronizerId: String,
      updateId: String,
      eventNumber: Int,
      contractId: String,
      choiceResult: String,
  ) {

    /** Throws [[UndecodablePeerVoteResult]] if the result cannot be decoded, e.g., because it is from
      * a newer Daml model. Unlike for ingestion, which would block the whole ACS store, this does not
      * store a placeholder: the peer has the actual vote, and a placeholder would lose it for good.
      * Backfilling stops until the app is updated.
      *
      * The peer may serve the result in any [[ChoiceResultFormat]], depending on its app version.
      * It is converted to [[ChoiceResultFormat.Transcode]], so the stored JSON does not depend on the peer.
      */
    def decode: PeerVoteResult =
      (for {
        transcoded <- transcodeChoiceResult(choiceResult).leftMap(new IllegalArgumentException(_))
        result <- Try(DsoRules_CloseVoteRequestResult.fromJson(transcoded)).toEither
      } yield PeerVoteResult(
        recordTime,
        synchronizerId,
        updateId,
        eventNumber,
        contractId,
        result,
        transcoded,
      )).valueOr(e => throw new UndecodablePeerVoteResult(updateId, recordTime, e))
  }

  /** The vote results in a transaction of the local update history, for backfilling them from there.
    * The same vote results as [[parseTransaction]] returns for the transaction, but like for the ones
    * backfilled from a peer, a result that cannot be decoded is not replaced by a placeholder.
    *
    * Throws [[UndecodablePeerVoteResult]] if a result cannot be decoded.
    */
  def backfilledVoteResults(
      tx: Transaction
  )(implicit elc: ErrorLoggingContext): Seq[PeerVoteResult] = {
    val mapping = Trees.getLocalEventIndices(tx)
    val recordTime = CantonTimestamp.assertFromInstant(tx.getRecordTime)
    tx.getEventsById.asScala.iterator.flatMap {
      case (nodeId, exercised: ExercisedEvent) =>
        Try(exercised match {
          case DsoRulesCloseVoteRequest(node) =>
            Some(
              PeerVoteResult(
                recordTime,
                tx.getSynchronizerId,
                tx.getUpdateId,
                mapping(nodeId).intValue,
                exercised.getContractId,
                node.result.value,
                tryEncodeChoiceResult(exercised),
              )
            )
          case _ => None
        }) match {
          case Success(result) => result
          case Failure(e) => throw new UndecodablePeerVoteResult(tx.getUpdateId, recordTime, e)
        }
      case _ => None
    }.toSeq
  }

  final class UndecodablePeerVoteResult(
      updateId: String,
      recordTime: CantonTimestamp,
      cause: Throwable,
  ) extends IllegalArgumentException(
        s"Failed to decode the vote result in update $updateId at record time $recordTime " +
          "that is being backfilled, this app might be too old",
        cause,
      )

  final case class InsertVoteResult(
      storeId: Int,
      recordTime: Long,
      synchronizerId: String2066,
      updateId: String2066,
      eventNumber: Int,
      contractId: String2066,
      voteActionName: String2066,
      voteRequesterName: String2066,
      voteAccepted: Boolean,
      voteTrackingCid: String2066,
      voteCompletedAt: Option[Long],
      voteEffectiveAt: Option[Long],
      choiceResult: String256M,
      choiceResultFormat: ChoiceResultFormat,
      error: Option[String] = None,
  ) extends PreparedIngestionAction {
    override def action = {
      sqlu"""
        insert into #$table(
          store_id,
          record_time,
          synchronizer_id,
          update_id,
          event_number,
          contract_id,
          vote_action_name,
          vote_requester_name,
          vote_accepted,
          vote_tracking_cid,
          vote_completed_at,
          vote_effective_at,
          choice_result,
          choice_result_format,
          error
        ) values (
          $storeId,
          ${recordTime},
          ${synchronizerId},
          ${updateId},
          ${eventNumber},
          ${contractId},
          ${voteActionName},
          ${voteRequesterName},
          ${voteAccepted},
          ${voteTrackingCid},
          ${voteCompletedAt},
          ${voteEffectiveAt},
          ${choiceResult}::jsonb,
          ${choiceResultFormat.dbValue},
          ${error}
        )
        on conflict do nothing
        """
    }
    override def pretty: Pretty[this.type] = {
      prettyOfClass(
        param("updateId", _.updateId.str.unquoted),
        param("voteActionName", _.voteActionName.str.unquoted),
        param("voteTrackingCid", _.voteTrackingCid.str.unquoted),
      )
    }
  }

  def parseTransaction(
      tx: Transaction,
      storeId: Int,
  )(implicit elc: ErrorLoggingContext): Seq[InsertVoteResult] = {
    val mapping = Trees.getLocalEventIndices(tx)
    val recordTime = CantonTimestamp.assertFromInstant(tx.getRecordTime).toMicros
    tx.getEventsById.asScala.iterator
      .flatMap { case (nodeId, event) =>
        lazy val eventNumber = mapping(nodeId).intValue
        event match {
          case exercised: ExercisedEvent =>
            // Only the nodes that are a CloseVoteRequest exercise can fail here, all other nodes are ignored.
            Try(exercised match {
              case DsoRulesCloseVoteRequest(node) =>
                Some(
                  toInsert(
                    node.result.value,
                    tryEncodeChoiceResult(exercised),
                    ChoiceResultFormat.Transcode,
                    exercised.getContractId,
                    storeId,
                    recordTime,
                    tx.getSynchronizerId,
                    tx.getUpdateId,
                    eventNumber,
                  )
                )
              case _ => None
            }) match {
              case Success(insert) => insert
              case Failure(e) =>
                // Throwing would stop the ingestion of the whole ACS store, which can't continue past this update.
                // Instead, keep the result as the ledger served it, so that a fixed version of the app can convert
                // it (see VotesStoreTranscodeTrigger), with placeholders for the columns derived from it.
                elc.error(
                  s"Failed to decode the vote result in update ${tx.getUpdateId} at record time $recordTime. " +
                    "Storing it as a Ledger API value instead.",
                  e,
                )
                Some(
                  toInsert(
                    placeholderResult(recordTime),
                    ValueJsonCodecProtobuf.serializeValue(exercised.getExerciseResult),
                    ChoiceResultFormat.LedgerApiValue,
                    exercised.getContractId,
                    storeId,
                    recordTime,
                    tx.getSynchronizerId,
                    tx.getUpdateId,
                    eventNumber,
                  ).copy(error =
                    // Not every exception has a message, and this must not throw either
                    Some(Option(e.getMessage).getOrElse(e.toString).take(MaxErrorLength))
                  )
                )
            }
          case _ => None
        }
      }
      .toSeq
      .sortBy(_.eventNumber)
  }

  /** Throws if the result cannot be encoded, like the codegen does if it cannot be decoded. */
  private def tryEncodeChoiceResult(exercised: ExercisedEvent): String =
    encodeChoiceResult(exercised.getExerciseResult).valueOr(err =>
      throw new IllegalArgumentException(s"Failed to encode the vote result: $err")
    )

  private def toInsert(
      result: DsoRules_CloseVoteRequestResult,
      choiceResult: String,
      choiceResultFormat: ChoiceResultFormat,
      contractId: String,
      storeId: Int,
      recordTime: Long,
      synchronizerId: String,
      updateId: String,
      eventNumber: Int,
  ): InsertVoteResult = {
    val outcome = VoteRequestOutcome.parse(result.outcome)
    InsertVoteResult(
      storeId = storeId,
      recordTime = recordTime,
      synchronizerId = String2066.tryCreate(synchronizerId),
      updateId = String2066.tryCreate(updateId),
      eventNumber = eventNumber,
      contractId = String2066.tryCreate(contractId),
      voteActionName = String2066.tryCreate(actionName(result.request.action)),
      voteRequesterName = String2066.tryCreate(result.request.requester),
      voteAccepted = outcome match { case _: Accepted => true; case _ => false },
      voteTrackingCid =
        String2066.tryCreate(result.request.trackingCid.toScala.fold("")(_.contractId)),
      voteCompletedAt = Some(toMicros(result.completedAt)),
      voteEffectiveAt = outcome.effectiveAt.map(toMicros),
      choiceResult = String256M.tryCreate(choiceResult),
      choiceResultFormat = choiceResultFormat,
    )
  }

  /** A fake vote result for a vote that could not be decoded, so that its row can be read like any other.
    * The row still identifies the vote (record time, update id, event number) and records the error.
    *
    * This should not happen in practice: all SVs are expected to upgrade their apps before a new Daml version
    * is voted in, so every app can decode every vote result that is created. Throwing instead would stop the
    * ingestion of the whole ACS store, which is why this only logs an error.
    */
  private def placeholderResult(recordTime: Long): DsoRules_CloseVoteRequestResult = {
    val at = CantonTimestamp.assertFromLong(recordTime).toInstant
    new DsoRules_CloseVoteRequestResult(
      new VoteRequest(
        FailedToParseVote,
        FailedToParseVote,
        new ExtActionRequiringConformation(com.daml.ledger.javaapi.data.Unit.getInstance()),
        new Reason("", FailedToParseVote),
        at,
        java.util.Map.of(),
        java.util.Optional.of(new VoteRequest.ContractId(FailedToParseVote)),
        java.util.Optional.of(at),
      ),
      at,
      java.util.List.of(),
      java.util.List.of(),
      new VRO_Expired(com.daml.ledger.javaapi.data.Unit.getInstance()),
    )
  }

  val FailedToParseVote = "<failed to parse vote>"

  /** Whether the JSON is the [[placeholderResult]] that app versions before
    * V089__votes_store_choice_result_format.sql stored for a result that they could not decode.
    */
  private def isPlaceholder(codegenJson: String): Boolean =
    Try(DsoRules_CloseVoteRequestResult.fromJson(codegenJson)).toOption
      .exists(_.request.requester == FailedToParseVote)

  private val MaxErrorLength = 1000

  private def toMicros(at: Instant): Long = CantonTimestamp.assertFromInstant(at).toMicros

  private def actionName(action: ActionRequiringConfirmation): String = action match {
    case a: ARC_DsoRules => a.dsoAction.getClass.getSimpleName
    case a: ARC_AmuletRules => a.amuletRulesAction.getClass.getSimpleName
    case a: ARC_AnsEntryContext => a.ansEntryContextAction.getClass.getSimpleName
    case _ => ""
  }
}
