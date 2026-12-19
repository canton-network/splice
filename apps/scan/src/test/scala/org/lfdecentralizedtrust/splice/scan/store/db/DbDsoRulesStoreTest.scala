// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.store.db

import com.daml.ledger.javaapi.data.{
  CreatedEvent,
  DamlRecord,
  Event,
  ExercisedEvent,
  Identifier,
  Transaction,
  Unit as damlUnit,
}
import com.daml.metrics.api.noop.NoOpMetricsFactory
import com.digitalasset.canton.concurrent.FutureSupervisor
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.lifecycle.FutureUnlessShutdown
import com.digitalasset.canton.logging.SuppressionRule
import com.digitalasset.canton.resource.DbStorage
import com.digitalasset.canton.tracing.TraceContext
import com.digitalasset.canton.util.MonadUtil
import com.digitalasset.canton.{HasActorSystem, HasExecutionContext, SynchronizerAlias}
import org.lfdecentralizedtrust.splice.codegen.java.splice.amulet.ValidatorRight
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.DsoRules
import org.lfdecentralizedtrust.splice.config.IngestionConfig
import org.lfdecentralizedtrust.splice.environment.{DarResources, RetryProvider}
import org.lfdecentralizedtrust.splice.scan.store.{ScanKeyValueStore, ScanStore}
import org.lfdecentralizedtrust.splice.store.MultiDomainAcsStore.IngestionSink.IngestionStart.{
  InitializeAcsAtLatestOffset,
  InitializeAcsAtOffset,
  ResumeAtOffset,
  UpdateHistoryInitAtLatestPrunedOffset,
}
import org.lfdecentralizedtrust.splice.store.db.TxLogQueries.TxLogStoreId
import org.lfdecentralizedtrust.splice.store.db.{DbKeyValueStore, SplicePostgresTest}
import org.lfdecentralizedtrust.splice.store.{
  HardLimit,
  KeyValueStore,
  Limit,
  PageLimit,
  StoreTestBase,
}
import org.lfdecentralizedtrust.splice.util.FutureUnlessShutdownUtil.futureUnlessShutdownToFuture
import org.lfdecentralizedtrust.splice.util.{
  Contract,
  ResourceTemplateDecoder,
  TemplateJsonDecoder,
  Trees,
  ValueJsonCodecProtobuf,
  ValueJsonCodecTranscode,
}
import org.slf4j.event.Level
import slick.dbio.DBIO
import slick.jdbc.canton.ActionBasedSQLInterpolation.Implicits.actionBasedSQLInterpolationCanton

import java.time.Instant
import java.util.Optional
import scala.concurrent.Future
import scala.jdk.CollectionConverters.*

class DbDsoRulesStoreTest
    extends StoreTestBase
    with DsoRulesFixtures
    with HasExecutionContext
    with HasActorSystem
    with SplicePostgresTest {

  private val participantName = "DbDsoRulesStoreTest"

  private val t1 = Instant.parse("2026-01-01T00:00:00Z")
  private val t2 = t1.plusSeconds(60)
  private val t3 = t2.plusSeconds(60)

  "DbDsoRulesStore" should {

    "ingest every DsoRules create" in {
      val fixtures = Seq(t1 -> dsoRules(1), t2 -> dsoRules(2), t3 -> dsoRules(3))
      for {
        stores <- mkStores()
        txs <- sequentially(fixtures) { case (recordTime, rules) =>
          ingest(stores, createTx(recordTime, Seq(rules)))
        }
        rows <- sequentially(fixtures.map(_._2))(rules =>
          stores.dsoRulesStore.lookupByContractId(rules.contractId.contractId)
        )
      } yield {
        forAll(fixtures.zip(txs).zip(rows)) { case (((recordTime, rules), tx), row) =>
          inside(row) { case Some(r) =>
            r.recordTime shouldBe CantonTimestamp.assertFromInstant(recordTime)
            r.synchronizerId shouldBe dummyDomain.toProtoPrimitive
            r.updateId shouldBe tx.getUpdateId
            r.eventNumber shouldBe 0
            r.contractId shouldBe rules.contractId.contractId
            r.packageId shouldBe DsoRules.TEMPLATE_ID_WITH_PACKAGE_ID.getPackageId
            r.error shouldBe None
            r.payloadFormat shouldBe DbDsoRulesStore.PayloadFormat.Transcode
            DsoRules.fromJson(r.payload) shouldBe rules.payload
          }
        }
      }
    }

    "store the payload in the JSON of the JSON Ledger API" in {
      val rules = dsoRules(1)
      for {
        stores <- mkStores()
        _ <- ingest(stores, createTx(t1, Seq(rules)))
        row <- stores.dsoRulesStore.lookupByContractId(rules.contractId.contractId)
      } yield {
        val expected = ValueJsonCodecTranscode
          .serializableContractPayload(created(rules))
          .valueOrFail("encode the payload")
        val stored = io.circe.parser.parse(row.value.payload).valueOrFail("parse the payload")
        stored shouldBe io.circe.parser.parse(expected).valueOrFail("parse the expected payload")
        // Trailing optional fields without a value are omitted
        val configKeys = stored.hcursor.downField("config").keys.value.toSeq
        configKeys should contain("decentralizedSynchronizer")
        configKeys should not contain "svOperationsSwitchOverTimes"
      }
    }

    "ignore everything that is not a DsoRules create" in {
      val other = validatorRight(1)
      for {
        stores <- mkStores()
        _ <- ingest(stores, createTx(t1, Seq(other)))
        _ <- ingest(stores, mkTx(_, Seq(dsoRulesExercise()), dummyDomain, recordTime = t2))
        rows <- listAllRows()
        byCid <- stores.dsoRulesStore.lookupByContractId(other.contractId.contractId)
      } yield {
        rows shouldBe empty
        byCid shouldBe None
      }
    }

    "ingest several creates in one transaction, numbering them like the votes store" in {
      val first = dsoRules(1)
      val second = dsoRules(2)
      for {
        stores <- mkStores()
        tx <- ingest(
          stores,
          offset =>
            mkTx(
              offset,
              Seq[Event](
                created(validatorRight(1)),
                created(first),
                created(second),
              ),
              dummyDomain,
              effectiveAt = t1,
              recordTime = t1,
            ),
        )
        rows <- listAllRows()
      } yield {
        val indices = Trees.getLocalEventIndices(tx)
        val expectedEventNumbers = tx.getEventsById.asScala.toSeq.collect {
          case (nodeId, created: CreatedEvent)
              if created.getTemplateId.getEntityName == "DsoRules" =>
            created.getContractId -> indices(nodeId.intValue).intValue
        }
        rows.map(r => r.contractId -> r.eventNumber) should contain theSameElementsInOrderAs
          expectedEventNumbers.sortBy(_._2)
        rows.map(_.contractId) shouldBe Seq(first, second).map(_.contractId.contractId)
      }
    }

    "ignore creates that are already in the store" in {
      val rules = dsoRules(1)
      for {
        stores <- mkStores()
        tx <- ingest(stores, createTx(t1, Seq(rules)))
        before <- listAllRows()
        inserts = DbDsoRulesStore.parseTransaction(tx, stores.dsoRulesStore.storeId)
        // Also when the same contract is inserted at a different position, as the backfilling might
        moved = inserts.map(i =>
          i.copy(recordTime = i.recordTime + 1, eventNumber = i.eventNumber + 1)
        )
        _ <- futureUnlessShutdownToFuture(
          storage.underlying.queryAndUpdate(
            DBIO.seq((inserts ++ moved).map(_.action)*),
            "test.reinsert",
          )
        )
        after <- listAllRows()
      } yield {
        inserts should have size 1
        before should have size 1
        after shouldBe before
      }
    }

    "backfill the DsoRules of transactions that were not ingested, and keep track of the progress" in {
      val first = dsoRules(1)
      val second = dsoRules(2)
      val earlier = createTx(t1, Seq(first))(nextOffset())
      val cursor =
        DbDsoRulesStore.DsoRulesBackfillCursor(CantonTimestamp.assertFromInstant(t1), 0, "")
      for {
        stores <- mkStores()
        store = stores.dsoRulesStore
        ingested <- ingest(stores, createTx(t2, Seq(second)))
        cursorBefore <- store.getBackfillingCursor()
        completeBefore <- store.isBackfillingComplete()
        // The DsoRules that the ingestion has stored already are left as they are
        _ <- store.insertBackfilledDsoRules(Seq(earlier, ingested), cursor)
        cursorAfter <- store.getBackfillingCursor()
        rows <- listAllRows()
        _ <- store.markBackfillingComplete()
        completeAfter <- store.isBackfillingComplete()
      } yield {
        cursorBefore shouldBe None
        completeBefore shouldBe false
        cursorAfter shouldBe Some(cursor)
        rows.map(_.contractId) shouldBe Seq(first, second).map(_.contractId.contractId)
        inside(rows.headOption) { case Some(row) =>
          row.recordTime shouldBe CantonTimestamp.assertFromInstant(t1)
          row.updateId shouldBe earlier.getUpdateId
          row.payloadFormat shouldBe DbDsoRulesStore.PayloadFormat.Transcode
          DsoRules.fromJson(row.payload) shouldBe first.payload
        }
        completeAfter shouldBe true
      }
    }

    "serve its DsoRules to peers backwards, ordered by record time, event number and contract id" in {
      // Two DsoRules with the same record time and event number, like the ones imported with a hard
      // synchronizer migration, and two DsoRules created in the same transaction
      val sameTime = Seq(dsoRules(1), dsoRules(2))
      val sameTx = Seq(dsoRules(3), dsoRules(4))
      val txs = sameTime.map(rules => createTx(t1, Seq(rules))(nextOffset())) :+
        createTx(t2, sameTx)(nextOffset())
      val start =
        DbDsoRulesStore.DsoRulesBackfillCursor(CantonTimestamp.assertFromInstant(t3), 0, "")
      def pages(
          store: DbDsoRulesStore,
          before: DbDsoRulesStore.DsoRulesBackfillCursor,
      ): Future[Seq[Seq[DbDsoRulesStore.HistoricalDsoRules]]] =
        store.listBackfillPage(before, PageLimit.tryCreate(3)).flatMap { page =>
          page.lastOption match {
            case None => Future.successful(Seq.empty)
            case Some(last) =>
              pages(
                store,
                DbDsoRulesStore
                  .DsoRulesBackfillCursor(last.recordTime, last.eventNumber, last.contractId),
              ).map(page +: _)
          }
        }
      for {
        stores <- mkStores()
        store = stores.dsoRulesStore
        _ <- store.insertBackfilledDsoRules(txs, start)
        served <- pages(store, start)
      } yield {
        val expected = (sameTime.map(rules => (t1, 0, rules.contractId.contractId)) ++
          sameTx.zipWithIndex.map { case (rules, i) =>
            (t2, i, rules.contractId.contractId)
          }).sortBy { case (t, eventNumber, contractId) => (t, eventNumber, contractId) }.reverse
        served.map(_.size) shouldBe Seq(3, 1)
        served.flatten.map(row =>
          (row.recordTime.toInstant, row.eventNumber, row.contractId)
        ) shouldBe
          expected
      }
    }

    "insert the DsoRules from peers, and keep track of the progress" in {
      val first = dsoRules(1)
      val second = dsoRules(2)
      def fromPeer(rules: Contract[DsoRules.ContractId, DsoRules], at: Instant) =
        DbDsoRulesStore.HistoricalDsoRules(
          CantonTimestamp.assertFromInstant(at),
          dummyDomain.toProtoPrimitive,
          s"peer-update-${rules.payload.epoch}",
          0,
          rules.contractId.contractId,
          DsoRules.TEMPLATE_ID_WITH_PACKAGE_ID.getPackageId,
          DbDsoRulesStore.PayloadFormat.Transcode,
          ValueJsonCodecTranscode
            .serializableContractPayload(created(rules))
            .valueOrFail("encode the payload"),
          None,
        )
      val cursor =
        DbDsoRulesStore.DsoRulesBackfillCursor(
          CantonTimestamp.assertFromInstant(t1),
          0,
          first.contractId.contractId,
        )
      for {
        stores <- mkStores()
        store = stores.dsoRulesStore
        ingested <- ingest(stores, createTx(t2, Seq(second)))
        // The DsoRules that the ingestion has stored already are left as they are
        _ <- store.insertPeerDsoRules(Seq(fromPeer(second, t2), fromPeer(first, t1)), cursor)
        cursorAfter <- store.getBackfillingCursor()
        rows <- listAllRows()
      } yield {
        cursorAfter shouldBe Some(cursor)
        rows.map(row => (row.contractId, row.updateId)) shouldBe Seq(
          first.contractId.contractId -> s"peer-update-${first.payload.epoch}",
          second.contractId.contractId -> ingested.getUpdateId,
        )
        forEvery(rows)(row => row.payloadFormat shouldBe DbDsoRulesStore.PayloadFormat.Transcode)
        DsoRules.fromJson(rows.headOption.value.payload) shouldBe first.payload
      }
    }

    "keep the DsoRules and the first ingested record time across a restart" in {
      val r1 = dsoRules(1)
      val r2 = dsoRules(2)
      for {
        stores <- mkStores()
        _ <- ingest(stores, createTx(t1, Seq(r1)))
        firstBefore <- stores.dsoRulesStore.getFirstIngestedRecordTime()
        restarted <- mkStores()
        _ <- ingest(restarted, createTx(t2, Seq(r2)))
        firstAfter <- restarted.dsoRulesStore.getFirstIngestedRecordTime()
        rows <- listAllRows()
      } yield {
        firstBefore shouldBe Some(CantonTimestamp.assertFromInstant(t1))
        firstAfter shouldBe firstBefore
        rows.map(_.contractId) shouldBe Seq(r1, r2).map(_.contractId.contractId)
      }
    }

    "record the record time of the first ingested transaction under its own key" in {
      for {
        stores <- mkStores()
        initially <- stores.dsoRulesStore.getFirstIngestedRecordTime()
        // A transaction without any DsoRules create
        _ <- ingest(stores, createTx(t1, Seq(validatorRight(1))))
        afterFirst <- stores.dsoRulesStore.getFirstIngestedRecordTime()
        _ <- ingest(stores, createTx(t2, Seq(dsoRules(1))))
        afterSecond <- stores.dsoRulesStore.getFirstIngestedRecordTime()
        votesKey <- {
          import KeyValueStore.timestampCodec
          stores.kvStore
            .readValueAndLogOnDecodingFailure[CantonTimestamp](
              DbVotesStore.firstIngestedRecordTimeKey(stores.dsoRulesStore.storeId)
            )
            .value
        }
      } yield {
        initially shouldBe None
        afterFirst shouldBe Some(CantonTimestamp.assertFromInstant(t1))
        afterSecond shouldBe afterFirst
        votesKey shouldBe None
      }
    }

    "not be reset by a token that does not match, which logs the token of this store" in {
      for {
        stores <- mkStores()
        _ <- ingest(stores, createTx(t1, Seq(dsoRules(1))))
        _ <- stores.dsoRulesStore.markBackfillingComplete()
        _ <- loggerFactory.assertLogsSeq(SuppressionRule.LevelAndAbove(Level.WARN))(
          mkStoresWith(stores.kvStore, resetToken = Some("not-the-token")),
          entries =>
            forExactly(1, entries)(
              _.errorMessage should include("does not reset the DsoRules store of this app")
            ),
        )
        first <- stores.dsoRulesStore.getFirstIngestedRecordTime()
        complete <- stores.dsoRulesStore.isBackfillingComplete()
        rows <- listAllRows()
      } yield {
        first shouldBe Some(CantonTimestamp.assertFromInstant(t1))
        complete shouldBe true
        rows should have size 1
      }
    }

    "be emptied by the token of this store, which is then replaced" in {
      def readToken(stores: Stores): Future[Option[String]] =
        stores.kvStore
          .readValueAndLogOnDecodingFailure[String](
            DbDsoRulesStore.resetTokenKey(stores.dsoRulesStore.storeId)
          )
          .value

      for {
        stores <- mkStores()
        _ <- ingest(stores, createTx(t1, Seq(dsoRules(1))))
        _ <- stores.dsoRulesStore.markBackfillingComplete()
        // An operator learns the token of this store by configuring anything else
        _ <- loggerFactory.assertLogsSeq(SuppressionRule.LevelAndAbove(Level.WARN))(
          mkStoresWith(stores.kvStore, resetToken = Some("not-the-token")),
          _ => succeed,
        )
        token <- readToken(stores)
        reset <- loggerFactory.assertLogsSeq(SuppressionRule.LevelAndAbove(Level.WARN))(
          mkStoresWith(stores.kvStore, resetToken = Some(token.value)),
          entries =>
            forExactly(1, entries)(
              _.warningMessage should include("Reset the DsoRules store of this app")
            ),
        )
        first <- reset.dsoRulesStore.getFirstIngestedRecordTime()
        cursor <- reset.dsoRulesStore.getBackfillingCursor()
        complete <- reset.dsoRulesStore.isBackfillingComplete()
        rows <- listAllRows()
        newToken <- readToken(reset)
      } yield {
        reset.dsoRulesStore.storeId shouldBe stores.dsoRulesStore.storeId
        first shouldBe empty
        cursor shouldBe empty
        complete shouldBe false
        rows shouldBe empty
        newToken.value should not be token.value
      }
    }

    "store a DsoRules whose payload cannot be encoded as a Ledger API value, with the error" in {
      val rules = dsoRules(1)
      // A package that is not bundled with the app, e.g., a newer version of splice-dso-governance
      val unknownPackage = new Identifier(
        "0" * 64,
        DsoRules.TEMPLATE_ID.getModuleName,
        DsoRules.TEMPLATE_ID.getEntityName,
      )
      val unencodable = withTemplateId(created(rules), unknownPackage)
      for {
        stores <- mkStores()
        storeId = stores.dsoRulesStore.storeId
        tx = mkTx(nextOffset(), Seq(unencodable), dummyDomain, effectiveAt = t1, recordTime = t1)
        inserts = loggerFactory.assertLogsSeq(SuppressionRule.Level(Level.ERROR))(
          DbDsoRulesStore.parseTransaction(tx, storeId),
          entries =>
            forExactly(1, entries)(
              _.message should include(
                s"Failed to encode the DsoRules ${rules.contractId.contractId}"
              )
            ),
        )
        _ <- futureUnlessShutdownToFuture(
          storage.underlying.queryAndUpdate(DBIO.seq(inserts.map(_.action)*), "test.insert")
        )
        row <- stores.dsoRulesStore.lookupByContractId(rules.contractId.contractId)
        // A DsoRules that can be encoded is still ingested afterwards
        other = dsoRules(2)
        _ <- ingest(stores, createTx(t2, Seq(other)))
        otherRow <- stores.dsoRulesStore.lookupByContractId(other.contractId.contractId)
      } yield {
        inside(row) { case Some(r) =>
          r.recordTime shouldBe CantonTimestamp.assertFromInstant(t1)
          r.updateId shouldBe tx.getUpdateId
          r.packageId shouldBe unknownPackage.getPackageId
          r.payloadFormat shouldBe DbDsoRulesStore.PayloadFormat.LedgerApiValue
          r.error.value should include("Unknown package")
          ValueJsonCodecProtobuf.deserializeValue(r.payload) shouldBe unencodable.getArguments
        }
        otherRow.value.error shouldBe None
        otherRow.value.payloadFormat shouldBe DbDsoRulesStore.PayloadFormat.Transcode
      }
    }

    "only return the DsoRules of its own store" in {
      val rules = dsoRules(1)
      for {
        stores <- mkStores()
        _ <- ingest(stores, createTx(t1, Seq(rules)))
        otherKv <- ScanKeyValueStore(
          dsoParty,
          mkParticipantId("DbDsoRulesStoreTestOther"),
          storage,
          loggerFactory,
        )
        other <- mkStoresWith(otherKv, "DbDsoRulesStoreTestOther")
        _ = other.dsoRulesStore.storeId should not be stores.dsoRulesStore.storeId
        byCid <- other.dsoRulesStore.lookupByContractId(rules.contractId.contractId)
        own <- stores.dsoRulesStore.lookupByContractId(rules.contractId.contractId)
      } yield {
        byCid shouldBe None
        own should not be empty
      }
    }
  }

  // Ingests in order
  private def sequentially[A, B](as: Seq[A])(f: A => Future[B]): Future[Seq[B]] =
    MonadUtil.sequentialTraverse(as)(f)

  private def validatorRight(n: Int): Contract[ValidatorRight.ContractId, ValidatorRight] =
    contract(
      identifier = ValidatorRight.TEMPLATE_ID_WITH_PACKAGE_ID,
      contractId = new ValidatorRight.ContractId(nextCid()),
      payload = new ValidatorRight(
        dsoParty.toProtoPrimitive,
        userParty(n).toProtoPrimitive,
        userParty(n).toProtoPrimitive,
      ),
    )

  private def dsoRulesExercise(): ExercisedEvent =
    new ExercisedEvent(
      Seq.empty.asJava,
      0,
      1,
      DsoRules.TEMPLATE_ID_WITH_PACKAGE_ID,
      getPackageName(DsoRules.TEMPLATE_ID_WITH_PACKAGE_ID),
      Optional.empty(),
      nextCid(),
      "DsoRules_SomeChoice",
      new DamlRecord(),
      Seq.empty.asJava,
      false,
      1,
      damlUnit.getInstance(),
      Seq.empty.asJava,
      false,
    )

  // The scan ACS store only ingests contracts of which the DSO party is a stakeholder
  private def created(contract: Contract[?, ?]): CreatedEvent =
    toCreatedEvent(contract, signatories = Seq(dsoParty))

  private def withTemplateId(event: CreatedEvent, templateId: Identifier): CreatedEvent =
    new CreatedEvent(
      event.getWitnessParties,
      event.getOffset,
      event.getNodeId,
      templateId,
      event.getPackageName,
      event.getContractId,
      event.getArguments,
      event.getCreatedEventBlob,
      event.getInterfaceViews,
      event.getFailedInterfaceViews,
      event.getContractKey,
      event.getSignatories,
      event.getObservers,
      event.createdAt,
      event.isAcsDelta,
      templateId.getPackageId,
    )

  private def createTx(recordTime: Instant, contracts: Seq[Contract[?, ?]])(
      offset: Long
  ): Transaction =
    mkTx(
      offset,
      contracts.map(created),
      dummyDomain,
      effectiveAt = recordTime,
      recordTime = recordTime,
    )

  private def ingest(stores: Stores, makeTx: Long => Transaction): Future[Transaction] =
    dummyDomain.ingestMulti(makeTx)(Seq(stores.scanStore.multiDomainAcsStore))

  private def listAllRows(): Future[Seq[DbDsoRulesStore.HistoricalDsoRules]] =
    futureUnlessShutdownToFuture(
      storage.query(
        sql"""select #${DbDsoRulesStore.columns} from #${DbDsoRulesStore.table}
              order by record_time, event_number"""
          .as[DbDsoRulesStore.HistoricalDsoRules],
        "test.listAllRows",
      )
    )

  private case class Stores(
      scanStore: ScanStore,
      dsoRulesStore: DbDsoRulesStore,
      kvStore: DbKeyValueStore,
  )

  private def mkStores(): Future[Stores] =
    ScanKeyValueStore(dsoParty, mkParticipantId(participantName), storage, loggerFactory)
      .flatMap(mkStoresWith(_))

  private def mkStoresWith(
      kvStore: DbKeyValueStore,
      participantName: String = participantName,
      resetToken: Option[String] = None,
  ): Future[Stores] = {
    val packageSignatures =
      ResourceTemplateDecoder.loadPackageSignaturesFromResources(
        DarResources.amulet.all ++
          DarResources.amuletNameService.all ++
          DarResources.dsoGovernance.all
      )
    implicit val templateJsonDecoder: TemplateJsonDecoder =
      new ResourceTemplateDecoder(packageSignatures, loggerFactory)

    val participantId = mkParticipantId(participantName)
    val ingestionSink =
      new DbDsoRulesStore.IngestionSink(storage, kvStore, resetToken, loggerFactory)
    for {
      scanStore <- DbScanStore.create(
        key = ScanStore.Key(dsoParty),
        storage,
        loggerFactory,
        RetryProvider(loggerFactory, timeouts, FutureSupervisor.Noop, NoOpMetricsFactory),
        domainMigrationId,
        synchronizerId = dummyDomain,
        participantId = participantId,
        IngestionConfig(),
        new DbScanStoreMetrics(new NoOpMetricsFactory(), loggerFactory, timeouts),
        defaultLimit = HardLimit.tryCreate(Limit.DefaultMaxPageSize),
        None,
        None,
        additionalIngestionSinks = Seq(ingestionSink),
      )(parallelExecutionContext, implicitly, implicitly, implicitly)
      dsoRulesStore = DbDsoRulesStore(
        TxLogStoreId.unwrap(scanStore.txLogStoreId),
        storage,
        kvStore,
        ingestionSink.initialized,
        loggerFactory,
      )
      initializeResult <- scanStore.multiDomainAcsStore.testIngestionSink.initialize(
        mockLedgerConnection()
      )
      _ <- initializeResult match {
        case ResumeAtOffset(_) | UpdateHistoryInitAtLatestPrunedOffset => Future.unit
        case InitializeAcsAtLatestOffset | InitializeAcsAtOffset(_) =>
          scanStore.multiDomainAcsStore.testIngestionSink.ingestAcs(nextOffset(), Seq.empty)
      }
      _ <- scanStore.domains.ingestionSink.ingestConnectedDomains(
        Map(SynchronizerAlias.tryCreate(dummyDomain.toProtoPrimitive) -> dummyDomain)
      )
    } yield Stores(scanStore, dsoRulesStore, kvStore)
  }

  override protected def cleanDb(
      storage: DbStorage
  )(implicit traceContext: TraceContext): FutureUnlessShutdown[?] =
    resetAllAppTables(storage)
}
