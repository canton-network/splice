// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.scan.store.db

import cats.data.NonEmptyList
import com.daml.ledger.javaapi.data.{CreatedEvent, Transaction}
import com.digitalasset.canton.config.CantonRequireTypes.{String2066, String256M}
import com.digitalasset.canton.discard.Implicits.DiscardOps
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.lifecycle.CloseContext
import com.digitalasset.canton.logging.pretty.Pretty
import com.digitalasset.canton.logging.{ErrorLoggingContext, NamedLoggerFactory, NamedLogging}
import com.digitalasset.canton.resource.DbStorage
import com.digitalasset.canton.tracing.TraceContext
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.DsoRules
import org.lfdecentralizedtrust.splice.scan.store.ScanKeyValueProvider
import org.lfdecentralizedtrust.splice.scan.store.dsorulesbackfilling.DsoRulesBackfillingStore
import org.lfdecentralizedtrust.splice.store.db.TxLogQueries.TxLogStoreId
import org.lfdecentralizedtrust.splice.store.db.{AcsJdbcTypes, DbKeyValueStore}
import org.lfdecentralizedtrust.splice.store.{
  AdditionalIngestionSink,
  KeyValueStore,
  LimitHelpers,
  PageLimit,
  PreparedIngestionAction,
  SetFirstIngestedRecordTime,
}
import org.lfdecentralizedtrust.splice.util.FutureUnlessShutdownUtil.futureUnlessShutdownToFuture
import org.lfdecentralizedtrust.splice.util.{
  PackageQualifiedName,
  Trees,
  ValueJsonCodecProtobuf,
  ValueJsonCodecTranscode,
}
import slick.dbio.DBIO
import slick.jdbc.canton.ActionBasedSQLInterpolation.Implicits.actionBasedSQLInterpolationCanton
import slick.jdbc.{GetResult, JdbcProfile, PostgresProfile}

import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.jdk.CollectionConverters.*
import scala.util.{Failure, Success, Try}

/** Historical DsoRules contracts: every DsoRules contract that was created since the ingestion of this store started.
  * DsoRules created before that are backfilled by [[DsoRulesStoreBackfilling]].
  *
  * The DsoRules that a vote result refers to (`votes_store_results.contract_id`, see [[DbVotesStore]])
  * can be looked up here, e.g. to resolve the SV names of the vote result to party ids.
  *
  * Owns table `dso_rules_store`, and the keys `dso_rules_store_first_ingested_record_time_<storeId>`,
  * `dso_rules_store_backfill_cursor_<storeId>` and `dso_rules_store_backfill_complete_<storeId>` in the
  * key value store.
  */
class DbDsoRulesStore private (
    storage: DbStorage,
    val storeId: Int,
    kvStore: DbKeyValueStore,
    override val initialized: Future[Unit],
    override protected val loggerFactory: NamedLoggerFactory,
)(implicit ec: ExecutionContext, closeContext: CloseContext)
    extends AcsJdbcTypes
    with DsoRulesBackfillingStore
    with LimitHelpers
    with NamedLogging {

  import DbDsoRulesStore.*

  override val profile: JdbcProfile = PostgresProfile

  /** The record time of the first transaction that the ingestion of this store has seen.
    * DsoRules created before that time are backfilled, see [[DsoRulesStoreBackfilling]].
    */
  override def getFirstIngestedRecordTime()(implicit
      tc: TraceContext
  ): Future[Option[CantonTimestamp]] = {
    import KeyValueStore.timestampCodec
    kvStore
      .readValueAndLogOnDecodingFailure[CantonTimestamp](firstIngestedRecordTimeKey(storeId))
      .value
  }

  def lookupByContractId(contractId: String)(implicit
      tc: TraceContext
  ): Future[Option[HistoricalDsoRules]] =
    futureUnlessShutdownToFuture(
      storage.query(
        sql"""select #$columns
              from #$table
              where store_id = $storeId and contract_id = ${lengthLimited(contractId)}
              limit 1""".as[HistoricalDsoRules].headOption,
        "DbDsoRulesStore.lookupByContractId",
      )
    )

  override def getBackfillingCursor()(implicit
      tc: TraceContext
  ): Future[Option[DsoRulesBackfillCursor]] = {
    import ScanKeyValueProvider.dsoRulesBackfillCursorCodec
    kvStore
      .readValueAndLogOnDecodingFailure[DsoRulesBackfillCursor](backfillCursorKey(storeId))
      .value
  }

  override def isBackfillingComplete()(implicit tc: TraceContext): Future[Boolean] =
    kvStore
      .readValueAndLogOnDecodingFailure[Boolean](backfillCompleteKey(storeId))
      .value
      .map(_.getOrElse(false))

  override def markBackfillingComplete()(implicit tc: TraceContext): Future[Unit] =
    kvStore.setValue(backfillCompleteKey(storeId), true).map { _ =>
      logger.info("DbDsoRulesStore backfilling is complete")
    }

  override def insertBackfilledDsoRules(
      transactions: Seq[Transaction],
      cursor: DsoRulesBackfillCursor,
  )(implicit tc: TraceContext): Future[Unit] = {
    import ScanKeyValueProvider.dsoRulesBackfillCursorCodec
    import profile.api.jdbcActionExtensionMethods
    val inserts = transactions.flatMap(parseTransaction(_, storeId))
    futureUnlessShutdownToFuture(
      storage.queryAndUpdate(
        DBIO
          .seq(inserts.map(_.action)*)
          .andThen(kvStore.setValueAction(backfillCursorKey(storeId), cursor))
          .transactionally,
        "DbDsoRulesStore.insertBackfilledDsoRules",
      )
    ).map(_ => ())
  }

  /** Inserts DsoRules backfilled from peers as they served them, and persists `cursor`
    * in the same transaction, so that backfilling never inserts the same page twice.
    * DsoRules that are in the store already are left as they are.
    */
  override def insertPeerDsoRules(
      rows: Seq[HistoricalDsoRules],
      cursor: DsoRulesBackfillCursor,
  )(implicit tc: TraceContext): Future[Unit] = {
    import ScanKeyValueProvider.dsoRulesBackfillCursorCodec
    import profile.api.jdbcActionExtensionMethods
    futureUnlessShutdownToFuture(
      storage.queryAndUpdate(
        DBIO
          .seq(rows.map(toInsert(_, storeId).action)*)
          .andThen(kvStore.setValueAction(backfillCursorKey(storeId), cursor))
          .transactionally,
        "DbDsoRulesStore.insertPeerDsoRules",
      )
    ).map(_ => ())
  }

  /** Serves [[DsoRulesStoreBackfilling]] running on a peer: a page of this store's own rows, strictly
    * before `before`, ordered backwards by `(record_time, event_number, contract_id)`.
    */
  def listBackfillPage(
      before: DsoRulesBackfillCursor,
      limit: PageLimit,
  )(implicit tc: TraceContext): Future[Seq[HistoricalDsoRules]] =
    futureUnlessShutdownToFuture(
      storage.query(
        sql"""select #$columns
              from #$table
              where store_id = $storeId
                and (record_time, event_number, contract_id) <
                    (${before.recordTime.toMicros}, ${before.eventNumber}, ${lengthLimited(
            before.contractId
          )})
              order by record_time desc, event_number desc, contract_id desc
              limit ${sqlLimit(limit)}""".as[HistoricalDsoRules],
        "DbDsoRulesStore.listBackfillPage",
      )
    )
}

object DbDsoRulesStore {

  /** The store id is the id of the TxLog store of the ACS store that ingests the DsoRules (see [[IngestionSink]]). */
  def apply(
      storeId: Int,
      storage: DbStorage,
      kvStore: DbKeyValueStore,
      initialized: Future[Unit],
      loggerFactory: NamedLoggerFactory,
  )(implicit ec: ExecutionContext, cc: CloseContext): DbDsoRulesStore =
    new DbDsoRulesStore(storage, storeId, kvStore, initialized, loggerFactory)

  val table = "dso_rules_store"

  // See DbVotesStore for why the store id is part of the key.
  def firstIngestedRecordTimeKey(storeId: Int): String =
    s"dso_rules_store_first_ingested_record_time_$storeId"
  def backfillCursorKey(storeId: Int): String =
    s"dso_rules_store_backfill_cursor_$storeId"
  def backfillCompleteKey(storeId: Int): String =
    s"dso_rules_store_backfill_complete_$storeId"
  def resetTokenKey(storeId: Int): String =
    s"dso_rules_store_reset_token_$storeId"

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
      storeName = "DsoRules store",
      configKey = "dso-rules-store-reset-token",
      tokenKey = resetTokenKey(storeId),
      stateKeys = Seq(
        firstIngestedRecordTimeKey(storeId),
        backfillCursorKey(storeId),
        backfillCompleteKey(storeId),
      ),
      // Scoped to this store: several scan apps share one database in tests.
      deleteRows = sqlu"delete from #$table where store_id = $storeId",
      loggerFactory,
    )

  /** Where [[DsoRulesStoreBackfilling]] should resume: every DsoRules at or after
    * `(recordTime, eventNumber, contractId)` in this order is in the store already, and backfilling
    * continues strictly before it. The contract id is part of the order, as DsoRules that were imported
    * with a hard synchronizer migration all have the same record time and event number.
    */
  final case class DsoRulesBackfillCursor(
      recordTime: CantonTimestamp,
      eventNumber: Int,
      contractId: String,
  )

  /** The columns of [[HistoricalDsoRules]], in the order that [[getResultHistoricalDsoRules]] reads them. */
  val columns =
    "record_time, synchronizer_id, update_id, event_number, contract_id, package_id, payload_format, payload, error"

  /** A row of `dso_rules_store`. */
  final case class HistoricalDsoRules(
      recordTime: CantonTimestamp,
      synchronizerId: String,
      updateId: String,
      eventNumber: Int,
      contractId: String,
      packageId: String,
      payloadFormat: PayloadFormat,
      payload: String,
      // Set if the payload is not in [[PayloadFormat.Transcode]] because it could not be encoded.
      error: Option[String],
  )

  /** The format of `payload`, see V091__dso_rules_store.sql. The same values as `votes_store_results.choice_result_format`. */
  sealed abstract class PayloadFormat(val dbValue: Int) extends Product with Serializable
  object PayloadFormat {

    /** The JSON of the JSON Ledger API, without trailing optional fields that have no value
      * ([[ValueJsonCodecTranscode]]).
      */
    case object Transcode extends PayloadFormat(1)

    /** The protobuf JSON encoding of the Ledger API value of the payload ([[ValueJsonCodecProtobuf]]).
      *
      * This is the fallback for a payload that could not be encoded in [[Transcode]], e.g. because
      * it does not match the bundled Daml types. Unlike [[Transcode]], the [[LedgerApiValue]] encoding
      * does not need the Daml types and thus cannot fail.
      * A later version of the app may convert such payloads to the desired [[Transcode]].
      */
    case object LedgerApiValue extends PayloadFormat(2)

    val all: Seq[PayloadFormat] = Seq(Transcode, LedgerApiValue)

    def tryFromDbValue(dbValue: Int): PayloadFormat =
      all
        .find(_.dbValue == dbValue)
        .getOrElse(throw new IllegalStateException(s"Unknown payload_format $dbValue"))
  }

  implicit val getResultHistoricalDsoRules: GetResult[HistoricalDsoRules] = GetResult { prs =>
    import prs.*
    HistoricalDsoRules(
      recordTime = CantonTimestamp.ofEpochMicro(<<[Long]),
      synchronizerId = <<[String],
      updateId = <<[String],
      eventNumber = <<[Int],
      contractId = <<[String],
      packageId = <<[String],
      payloadFormat = PayloadFormat.tryFromDbValue(<<[Int]),
      payload = <<[String],
      error = <<[Option[String]],
    )
  }

  /** Ingests the DsoRules together with the ACS and the TxLog of the ACS store, using the id of its
    * TxLog store as the store id, like [[DbVotesStore.IngestionSink]].
    */
  class IngestionSink(
      storage: DbStorage,
      kvStore: DbKeyValueStore,
      resetToken: Option[String],
      override protected val loggerFactory: NamedLoggerFactory,
  )(implicit ec: ExecutionContext, cc: CloseContext)
      extends AdditionalIngestionSink
      with NamedLogging {

    @SuppressWarnings(Array("org.wartremover.warts.Var"))
    @volatile
    private var ingestionStateInitialized: Boolean = false

    private val initializedPromise = Promise[Unit]()

    /** See [[DbVotesStore.IngestionSink.initialized]]. */
    val initialized: Future[Unit] = initializedPromise.future

    override def initialize(
        txLogStoreId: TxLogStoreId
    )(implicit tc: TraceContext): Future[Unit] = {
      // See DbVotesStore.IngestionSink.initialize: a reset deletes the first ingested record
      // time, which `prepareBatch` only writes while this is false.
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
      val actions: List[PreparedIngestionAction] =
        transactions.toList.flatMap(parseTransaction(_, storeId))
      if (ingestionStateInitialized) {
        actions
      } else {
        val firstRecordTime = CantonTimestamp.assertFromInstant(transactions.head.getRecordTime)
        SetFirstIngestedRecordTime(
          kvStore,
          firstIngestedRecordTimeKey(storeId),
          firstRecordTime,
        ) +: actions
      }
    }

    override def onTransactionCommitted(
        transactions: NonEmptyList[Transaction]
    )(implicit tc: TraceContext): Unit =
      // See DbVotesStore.IngestionSink: a best-effort optimization, SetFirstIngestedRecordTime
      // does nothing if the value is already set.
      ingestionStateInitialized = true
  }

  val dsoRulesName = PackageQualifiedName.fromJavaCodegenCompanion(DsoRules.COMPANION)

  /** The DsoRules creates in the transaction, of any package version.
    *
    * A payload that cannot be encoded in [[PayloadFormat.Transcode]] is stored in [[PayloadFormat.LedgerApiValue]],
    * with the error. This should not happen in practice: Scan is upgraded before a new Daml version is vetted,
    * so it bundles the package of every DsoRules that is created. Throwing instead would stop the ingestion
    * of the whole ACS store.
    */
  def parseTransaction(
      tx: Transaction,
      storeId: Int,
  )(implicit elc: ErrorLoggingContext): Seq[InsertDsoRules] = {
    lazy val mapping = Trees.getLocalEventIndices(tx)
    val recordTime = CantonTimestamp.assertFromInstant(tx.getRecordTime).toMicros
    tx.getEventsById.asScala.iterator
      .collect {
        case (nodeId, created: CreatedEvent)
            if PackageQualifiedName.fromEvent(created) == dsoRulesName =>
          val transcoded =
            Try(ValueJsonCodecTranscode.serializableContractPayload(created)) match {
              case Success(result) => result
              case Failure(e) => Left(e.toString)
            }
          transcoded.left.foreach(err =>
            elc.error(
              s"Failed to encode the DsoRules ${created.getContractId} created in update ${tx.getUpdateId} " +
                s"at record time $recordTime. Storing it as a Ledger API value instead: $err"
            )
          )
          val (payloadFormat, payload) = transcoded match {
            case Right(json) => (PayloadFormat.Transcode, json)
            case Left(_) =>
              (
                PayloadFormat.LedgerApiValue,
                ValueJsonCodecProtobuf.serializeValue(created.getArguments),
              )
          }
          InsertDsoRules(
            storeId = storeId,
            recordTime = recordTime,
            synchronizerId = String2066.tryCreate(tx.getSynchronizerId),
            updateId = String2066.tryCreate(tx.getUpdateId),
            eventNumber = mapping(nodeId).intValue,
            contractId = String2066.tryCreate(created.getContractId),
            packageId = String2066.tryCreate(created.getTemplateId.getPackageId),
            payloadFormat = payloadFormat,
            payload = String256M.tryCreate(payload),
            error = transcoded.left.toOption.map(_.take(MaxErrorLength)),
          )
      }
      .toSeq
      .sortBy(_.eventNumber)
  }

  private val MaxErrorLength = 1000

  private def toInsert(row: HistoricalDsoRules, storeId: Int): InsertDsoRules =
    InsertDsoRules(
      storeId = storeId,
      recordTime = row.recordTime.toMicros,
      synchronizerId = String2066.tryCreate(row.synchronizerId),
      updateId = String2066.tryCreate(row.updateId),
      eventNumber = row.eventNumber,
      contractId = String2066.tryCreate(row.contractId),
      packageId = String2066.tryCreate(row.packageId),
      payloadFormat = row.payloadFormat,
      payload = String256M.tryCreate(row.payload),
      error = row.error,
    )

  final case class InsertDsoRules(
      storeId: Int,
      recordTime: Long,
      synchronizerId: String2066,
      updateId: String2066,
      eventNumber: Int,
      contractId: String2066,
      packageId: String2066,
      payloadFormat: PayloadFormat,
      payload: String256M,
      error: Option[String],
  ) extends PreparedIngestionAction {
    override def action =
      sqlu"""
        insert into #$table(
          store_id,
          record_time,
          synchronizer_id,
          update_id,
          event_number,
          contract_id,
          package_id,
          payload_format,
          payload,
          error
        ) values (
          $storeId,
          $recordTime,
          $synchronizerId,
          $updateId,
          $eventNumber,
          $contractId,
          $packageId,
          ${payloadFormat.dbValue},
          $payload::jsonb,
          $error
        )
        on conflict (store_id, contract_id) do nothing
        """

    override def pretty: Pretty[this.type] =
      prettyOfClass(
        param("updateId", _.updateId.str.unquoted),
        param("contractId", _.contractId.str.unquoted),
      )
  }
}
