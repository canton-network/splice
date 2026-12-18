package org.lfdecentralizedtrust.splice.store.db

import org.lfdecentralizedtrust.splice.scan.store.ScanKeyValueStore
import cats.data.NonEmptyVector
import com.daml.ledger.javaapi.data.Unit as damlUnit
import com.daml.ledger.javaapi.data.codegen.ContractId
import com.daml.metrics.api.noop.NoOpMetricsFactory
import org.lfdecentralizedtrust.splice.environment.DarResources
import org.lfdecentralizedtrust.splice.environment.ledger.api.TransactionTreeUpdate
import org.lfdecentralizedtrust.splice.scan.store.AcsSnapshotStore
import org.lfdecentralizedtrust.splice.store.{
  HardLimit,
  HistoryMetrics,
  PageLimit,
  StoreErrors,
  StoreTestBase,
  UpdateHistory,
  UpdateHistoryTestBase,
}
import org.lfdecentralizedtrust.splice.util.{Contract, HoldingsSummary, PackageQualifiedName}
import org.lfdecentralizedtrust.splice.util.FutureUnlessShutdownUtil.FutureUnlessShutdownOps
import com.digitalasset.canton.config.NonNegativeDuration
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.lifecycle.FutureUnlessShutdown
import com.digitalasset.canton.resource.DbStorage
import com.digitalasset.canton.topology.PartyId
import com.digitalasset.canton.tracing.TraceContext
import com.digitalasset.canton.util.MonadUtil
import com.digitalasset.canton.{HasActorSystem, HasExecutionContext}
import io.grpc.StatusRuntimeException
import org.lfdecentralizedtrust.splice.codegen.java.splice.round as roundCodegen
import org.lfdecentralizedtrust.splice.store.UpdateHistory.BackfillingRequirement
import org.scalatest.Succeeded

import java.time.Instant
import scala.concurrent.Future
import scala.concurrent.duration.DurationInt
import scala.util.{Failure, Success}
import StoreTestBase.*
import org.lfdecentralizedtrust.splice.scan.store.AcsSnapshotStore.{
  IncrementalAcsSnapshotTable,
  AcsSnapshot,
}
import org.lfdecentralizedtrust.splice.scan.automation.PruneAcsSnapshotsTrigger
import org.lfdecentralizedtrust.splice.http.v0.definitions.ActiveContract
import org.lfdecentralizedtrust.splice.scan.admin.http.ScanHttpEncodings
import org.lfdecentralizedtrust.splice.scan.config.{AnalyzableTimeWindowConfig, ScanStorageConfig}
import org.lfdecentralizedtrust.splice.scan.store.bulk.AcsSnapshotSeed
import io.circe.syntax.*
import org.lfdecentralizedtrust.splice.scan.config.ScanStorageConfigs.scanStorageConfigV1
import org.lfdecentralizedtrust.splice.store.db.AcsJdbcTypes.StoreMemberId

trait AcsSnapshotStoreTests extends AcsSnapshotStoreTestHelpers {

  "AcsSnapshotStoreTest" should {

    "lookupSnapshotBefore" should {

      "return None when no snapshot is available" in {
        for {
          updateHistory <- mkUpdateHistory()
          store = mkStore(updateHistory)
          resultBefore <- store.lookupSnapshotAtOrBefore(
            DefaultMigrationId,
            CantonTimestamp.MaxValue,
          )
          resultAfter <- store.lookupSnapshotAfter(DefaultMigrationId, CantonTimestamp.MinValue)
        } yield {
          resultBefore should be(None)
          resultAfter should be(None)
        }
      }

      "only return the last snapshot of the passed migration id" in {
        for {
          updateHistory <- mkUpdateHistory()
          store = mkStore(updateHistory)
          _ <- ingestCreate(
            updateHistory,
            amuletRules(),
            timestamp1.minusSeconds(1L),
          )
          _ <- store.insertNewSnapshot(nextTable, DefaultMigrationId, timestamp1)
          result <- store.lookupSnapshotAtOrBefore(migrationId = 1L, CantonTimestamp.MaxValue)
        } yield result should be(None)
      }

      "only return the last snapshot of the active history id" in {
        for {
          originalUpdateHistory <- mkUpdateHistory(participantId = "original")
          originalStore = mkStore(originalUpdateHistory)
          activeUpdateHistory <- mkUpdateHistory(participantId = "active")
          activeStore = mkStore(activeUpdateHistory)
          _ <- ingestCreate(
            originalUpdateHistory,
            amuletRules(),
            timestamp1.minusSeconds(1L),
          )
          _ <- originalStore.insertNewSnapshot(nextTable, DefaultMigrationId, timestamp1)
          result <- activeStore.lookupSnapshotAtOrBefore(
            migrationId = activeStore.currentMigrationId,
            CantonTimestamp.MaxValue,
          )
        } yield result should be(None)
      }

      "return correct snapshots before and after given timestamps" in {
        for {
          updateHistory <- mkUpdateHistory()
          store = mkStore(updateHistory)
          _ <- MonadUtil.sequentialTraverse(Seq(timestamp1, timestamp2, timestamp3)) { timestamp =>
            for {
              _ <- ingestCreate(
                updateHistory,
                openMiningRound(dsoParty, 0L, 1.0),
                timestamp.minusSeconds(1L),
              )
              _ <- store.insertNewSnapshot(nextTable, DefaultMigrationId, timestamp)
            } yield ()
          }
          resultBefore4 <- store.lookupSnapshotAtOrBefore(DefaultMigrationId, timestamp4)
          firstResult <- store.lookupSnapshotAfter(DefaultMigrationId, CantonTimestamp.MinValue)
          secondResult <- store.lookupSnapshotAfter(
            DefaultMigrationId,
            firstResult.value.snapshotRecordTime,
          )
        } yield {
          resultBefore4.map(_.snapshotRecordTime) should be(Some(timestamp3))
          firstResult.map(_.snapshotRecordTime) should be(Some(timestamp1))
          secondResult.map(_.snapshotRecordTime) should be(Some(timestamp2))
        }
      }

    }

    "snapshotting" should {

      "fail when attempting to create two snapshots with the same record time" in {
        for {
          updateHistory <- mkUpdateHistory()
          store = mkStore(updateHistory)
          _ <- ingestCreate(
            updateHistory,
            amuletRules(),
            timestamp1.minusSeconds(1L),
          )
          _ <- store.insertNewSnapshot(nextTable, DefaultMigrationId, timestamp1)
          result <- store
            .insertNewSnapshot(nextTable, DefaultMigrationId, timestamp1)
            .transform {
              case Success(_) =>
                Failure(new RuntimeException("This insert shouldn't have succeeded!"))
              case Failure(ex)
                  if ex.getMessage.contains(
                    "ERROR: duplicate key value violates unique constraint \"acs_snapshot_pkey\""
                  ) || ex.getMessage.matches(".*relation .* already exists.*") =>
                Success("OK")
              case Failure(ex) =>
                Failure(ex)
            }
        } yield result should be("OK")
      }

      "build snapshots incrementally" in {
        // each snapshot has a new contract
        val contracts = timestamps.zipWithIndex.map { case (_, i) =>
          openMiningRound(dsoParty, (i + 3).toLong, 1.0)
        }
        val expectedContractsPerTimestamp = timestamps.zipWithIndex.map { case (tx, idx) =>
          tx -> contracts.slice(0, idx + 1)
        }.toMap

        for {
          updateHistory <- mkUpdateHistory()
          store = mkStore(updateHistory)
          _ <- MonadUtil.sequentialTraverse(
            Seq(timestamp1, timestamp2, timestamp3, timestamp4).zipWithIndex
          ) { case (timestamp, i) =>
            for {
              _ <- ingestCreate(
                updateHistory,
                contracts(i),
                timestamp.minusSeconds(10L).plusSeconds(i.toLong),
              )
              _ <- store.insertNewSnapshot(nextTable, DefaultMigrationId, timestamp)
              contractsInSnapshot <- queryAll(store, timestamp)
            } yield contractsInSnapshot.createdEventsInPage.map(_.event.getContractId) should be(
              expectedContractsPerTimestamp(timestamp).map(_.contractId.contractId)
            )
          }
        } yield Succeeded
      }

      "include the ACS in the snapshots" in {
        val acs = Seq(
          openMiningRound(dsoParty, 0L, 1.0),
          openMiningRound(dsoParty, 1L, 1.0),
          openMiningRound(dsoParty, 2L, 1.0),
        )
        val omr1 = openMiningRound(dsoParty, 3L, 1.0)
        val omr2 = openMiningRound(dsoParty, 4L, 1.0)
        for {
          updateHistory <- mkUpdateHistory()
          store = mkStore(updateHistory)
          _ <- ingestAcs(updateHistory, acs)
          // t1
          _ <- ingestCreate(
            updateHistory,
            omr1,
            timestamp1,
          )
          _ <- store.insertNewSnapshot(nextTable, DefaultMigrationId, timestamp1)
          // t2
          _ <- ingestCreate(
            updateHistory,
            omr2,
            timestamp2,
          )
          _ <- store.lookupSnapshotAtOrBefore(DefaultMigrationId, timestamp2)
          _ <- store.insertNewSnapshot(nextTable, DefaultMigrationId, timestamp2)
          result <- queryAll(store, timestamp2)
        } yield result.createdEventsInPage.map(_.event.getContractId) should be(
          (acs ++ Seq(omr1, omr2)).map(_.contractId.contractId)
        )
      }

      "exercises remove from the ACS" in {
        // t1 -> create
        // t2 -> archives
        // t3 -> creates a different one and exercises a non-consuming choice on it
        val toArchive = openMiningRound(dsoParty, 1L, 1.0)
        val alwaysThere = openMiningRound(dsoParty, 0L, 1.0) // without it there's no snapshots
        val toCreateT3 = openMiningRound(dsoParty, 3L, 1.0)
        for {
          updateHistory <- mkUpdateHistory()
          store = mkStore(updateHistory)
          // t1
          _ <- ingestCreate(updateHistory, alwaysThere, timestamp1.minusSeconds(2L))
          _ <- ingestCreate(updateHistory, toArchive, timestamp1.minusSeconds(1L))
          _ <- store.insertNewSnapshot(nextTable, DefaultMigrationId, timestamp1)
          // t2
          _ <- ingestArchive(updateHistory, toArchive, timestamp2.minusSeconds(2L))
          _ <- store.insertNewSnapshot(nextTable, DefaultMigrationId, timestamp2)
          // t3
          _ <- ingestCreate(updateHistory, toCreateT3, timestamp3.minusSeconds(2L))
          _ <- ingestNonConsuming(updateHistory, toCreateT3, timestamp3.minusSeconds(1L))
          _ <- store.insertNewSnapshot(nextTable, DefaultMigrationId, timestamp3)
          // querying at the end to prove anything happening in between doesn't matters
          afterT1 <- queryAll(store, timestamp1)
          afterT2 <- queryAll(store, timestamp2)
          afterT3 <- queryAll(store, timestamp3)
        } yield {
          afterT1.createdEventsInPage.map(_.event.getContractId) should be(
            Seq(alwaysThere, toArchive).map(_.contractId.contractId)
          )
          afterT2.createdEventsInPage.map(_.event.getContractId) should be(
            Seq(alwaysThere).map(_.contractId.contractId)
          )
          afterT3.createdEventsInPage.map(_.event.getContractId) should be(
            Seq(alwaysThere, toCreateT3).map(_.contractId.contractId)
          )
        }
      }
    }

    "queryAcsSnapshot" should {

      "filter by party" in {
        val p1 = openMiningRound(dsoParty, 1L, 1.0)
        val p2 = openMiningRound(dsoParty, 2L, 1.0)
        val bothParties = openMiningRound(dsoParty, 3L, 1.0)
        for {
          updateHistory <- mkUpdateHistory()
          store = mkStore(updateHistory)
          // t1
          _ <- ingestCreate(
            updateHistory,
            p1,
            timestamp1.minusSeconds(3L),
            signatories = Seq(providerParty(1)),
          )
          _ <- ingestCreate(
            updateHistory,
            p2,
            timestamp1.minusSeconds(2L),
            signatories = Seq(providerParty(2)),
          )
          _ <- ingestCreate(
            updateHistory,
            bothParties,
            timestamp1.minusSeconds(1L),
            signatories = Seq(providerParty(1), providerParty(2)),
          )
          _ <- store.insertNewSnapshot(nextTable, DefaultMigrationId, timestamp1)
          resultParty1 <- store.queryAcsSnapshot(
            DefaultMigrationId,
            timestamp1,
            None,
            PageLimit.tryCreate(10),
            Seq(providerParty(1)),
            Seq.empty,
          )
          resultParty2 <- store.queryAcsSnapshot(
            DefaultMigrationId,
            timestamp1,
            None,
            PageLimit.tryCreate(10),
            Seq(providerParty(2)),
            Seq.empty,
          )
          resultBothParties <- store.queryAcsSnapshot(
            DefaultMigrationId,
            timestamp1,
            None,
            PageLimit.tryCreate(10),
            Seq(providerParty(1), providerParty(2)),
            Seq.empty,
          )
        } yield {
          resultParty1.createdEventsInPage.map(_.event.getContractId) should be(
            Seq(p1, bothParties).map(_.contractId.contractId)
          )
          resultParty2.createdEventsInPage.map(_.event.getContractId) should be(
            Seq(p2, bothParties).map(_.contractId.contractId)
          )
          resultBothParties.createdEventsInPage.map(_.event.getContractId) should be(
            Seq(p1, p2, bothParties).map(_.contractId.contractId)
          )
        }
      }

      "filter by template id" in {
        val t1 = openMiningRound(dsoParty, 1L, 1.0)
        val t2 = closedMiningRound(dsoParty, 2L)
        for {
          updateHistory <- mkUpdateHistory()
          store = mkStore(updateHistory)
          // t1
          _ <- ingestCreate(
            updateHistory,
            t1,
            timestamp1.minusSeconds(2L),
            signatories = Seq(dsoParty),
          )
          _ <- ingestCreate(
            updateHistory,
            t2,
            timestamp1.minusSeconds(1L),
            signatories = Seq(dsoParty),
          )
          _ <- store.insertNewSnapshot(nextTable, DefaultMigrationId, timestamp1)
          resultTemplate1 <- store.queryAcsSnapshot(
            DefaultMigrationId,
            timestamp1,
            None,
            PageLimit.tryCreate(10),
            Seq.empty,
            Seq(PackageQualifiedName.getFromResources(t1.identifier)),
          )
          resultTemplate2 <- store.queryAcsSnapshot(
            DefaultMigrationId,
            timestamp1,
            None,
            PageLimit.tryCreate(10),
            Seq.empty,
            Seq(PackageQualifiedName.getFromResources(t2.identifier)),
          )
        } yield {
          resultTemplate1.createdEventsInPage.map(_.event.getContractId) should be(
            Seq(t1).map(_.contractId.contractId)
          )
          resultTemplate2.createdEventsInPage.map(_.event.getContractId) should be(
            Seq(t2).map(_.contractId.contractId)
          )
        }
      }

      "filter by both" in {
        val ok = openMiningRound(providerParty(1), 1L, 1.0)
        val differentParty = openMiningRound(providerParty(2), 2L, 1.0)
        val differentTemplate = closedMiningRound(providerParty(1), 3L)
        for {
          updateHistory <- mkUpdateHistory()
          store = mkStore(updateHistory)
          // t1
          _ <- ingestCreate(
            updateHistory,
            ok,
            timestamp1.minusSeconds(3L),
            signatories = Seq(providerParty(1)),
          )
          _ <- ingestCreate(
            updateHistory,
            differentParty,
            timestamp1.minusSeconds(2L),
            signatories = Seq(providerParty(2)),
          )
          _ <- ingestCreate(
            updateHistory,
            differentTemplate,
            timestamp1.minusSeconds(1L),
            signatories = Seq(providerParty(1)),
          )
          _ <- store.insertNewSnapshot(nextTable, DefaultMigrationId, timestamp1)
          result <- store.queryAcsSnapshot(
            DefaultMigrationId,
            timestamp1,
            None,
            PageLimit.tryCreate(10),
            Seq(providerParty(1)),
            Seq(PackageQualifiedName.getFromResources(ok.identifier)),
          )
        } yield {
          result.createdEventsInPage.map(_.event.getContractId) should be(
            Seq(ok).map(_.contractId.contractId)
          )
        }
      }

      def queryRecursive(
          store: AcsSnapshotStore,
          after: Option[AcsSnapshotStore.QueryAcsSnapshotPaginationToken],
          acc: Vector[String],
          partyIds: Seq[PartyId],
          templates: Seq[PackageQualifiedName],
      ): Future[Vector[String]] = {
        store
          .queryAcsSnapshot(
            DefaultMigrationId,
            timestamp1,
            after,
            PageLimit.tryCreate(1),
            partyIds,
            templates,
          )
          .flatMap { result =>
            val newAcc = acc ++ result.createdEventsInPage.map(_.event.getContractId)
            result.afterToken match {
              case Some(value) => queryRecursive(store, Some(value), newAcc, partyIds, templates)
              case None => Future.successful(newAcc)
            }
          }
      }

      "paginate" in {
        val contracts = (1 to 10).map { i =>
          openMiningRound(dsoParty, i.toLong, 1.0)
        }
        for {
          updateHistory <- mkUpdateHistory()
          store = mkStore(updateHistory)
          // t1
          _ <- MonadUtil.sequentialTraverse(contracts.zipWithIndex) { case (contract, i) =>
            ingestCreate(
              updateHistory,
              contract,
              timestamp1.minusSeconds(10L - i.toLong),
            )
          }
          _ <- store.insertNewSnapshot(nextTable, DefaultMigrationId, timestamp1)
          result <- queryRecursive(store, None, Vector.empty, Seq.empty, Seq.empty)
        } yield {
          result should be(contracts.map(_.contractId.contractId))
        }
      }

      "paginate with filters by both party and template" in {
        val okParty = providerParty(1)
        val ok = (1 to 10).map(n => openMiningRound(okParty, n.toLong, n.toDouble))
        val badParty = providerParty(2)
        val differentParty =
          (1 to 10).map(n => openMiningRound(badParty, n.toLong, n.toDouble * 10))
        val differentTemplate = (1 to 10).map(n => closedMiningRound(okParty, n.toLong))
        for {
          updateHistory <- mkUpdateHistory()
          store = mkStore(updateHistory)
          // t1
          _ <- MonadUtil.sequentialTraverse(ok.zipWithIndex) { case (contract, i) =>
            ingestCreate(
              updateHistory,
              contract,
              timestamp1.minusSeconds(100L - i.toLong),
              signatories = Seq(okParty, dsoParty),
            )
          }
          _ <- MonadUtil.sequentialTraverse(differentParty.zipWithIndex) { case (contract, i) =>
            ingestCreate(
              updateHistory,
              contract,
              timestamp1.minusSeconds(100L - i.toLong),
              signatories = Seq(badParty, dsoParty),
            )
          }
          _ <- MonadUtil.sequentialTraverse(differentTemplate.zipWithIndex) { case (contract, i) =>
            ingestCreate(
              updateHistory,
              contract,
              timestamp1.minusSeconds(100L - i.toLong),
              signatories = Seq(okParty, dsoParty),
            )
          }
          _ <- store.insertNewSnapshot(nextTable, DefaultMigrationId, timestamp1)
          result <- queryRecursive(
            store,
            None,
            Vector.empty,
            Seq(providerParty(1)),
            Seq(
              PackageQualifiedName.getFromResources(
                roundCodegen.OpenMiningRound.TEMPLATE_ID_WITH_PACKAGE_ID
              )
            ),
          )
        } yield {
          result should be(ok.map(_.contractId.contractId))
        }
      }

      "paginate without duplicates when contracts match several parties" in {
        val contracts = (1 to 5).map(n => openMiningRound(dsoParty, n.toLong, 1.0))
        val onlyParty1 = openMiningRound(dsoParty, 6L, 1.0)
        for {
          updateHistory <- mkUpdateHistory()
          store = mkStore(updateHistory)
          _ <- MonadUtil.sequentialTraverse(contracts.zipWithIndex) { case (contract, i) =>
            ingestCreate(
              updateHistory,
              contract,
              timestamp1.minusSeconds(100L - i.toLong),
              signatories = Seq(providerParty(1), dsoParty, providerParty(2)),
            )
          }
          _ <- ingestCreate(
            updateHistory,
            onlyParty1,
            timestamp1.minusSeconds(1L),
            signatories = Seq(providerParty(1), dsoParty),
          )
          _ <- store.insertNewSnapshot(nextTable, DefaultMigrationId, timestamp1)
          result <- queryRecursive(
            store,
            None,
            Vector.empty,
            Seq(providerParty(1), providerParty(2)),
            Seq.empty,
          )
          resultWithDso <- queryRecursive(
            store,
            None,
            Vector.empty,
            Seq(providerParty(1), dsoParty, providerParty(2)),
            Seq.empty,
          )
          resultWithDsoOnly <- queryRecursive(
            store,
            None,
            Vector.empty,
            Seq(dsoParty),
            Seq.empty,
          )
        } yield {
          result should be((contracts :+ onlyParty1).map(_.contractId.contractId))
          result should be(resultWithDso)
          result should be(resultWithDsoOnly)
        }
      }

    }

    "getHoldingsState" should {

      "only include contracts where the parties provided are owners, not just stakeholders" in {
        val wantedParty1 = providerParty(1)
        val wantedParty2 = providerParty(2)
        val ignoredParty = providerParty(3)
        // We include amulets and locked amulets in an older version
        // as a regression test for #14758
        val amulet1 = amulet(wantedParty1, 10, 1L, 1.0, version = DarResources.amulet_0_1_4)
        val amulet2 = amulet(wantedParty2, 20, 2L, 1.0)
        val ignoredAmulet = amulet(ignoredParty, 666, 1L, 1.0)
        val lockedAmulet1 =
          lockedAmulet(wantedParty1, 30, 1L, 0.5, version = DarResources.amulet_0_1_4)
        val lockedAmulet2 = lockedAmulet(wantedParty2, 40, 2L, 0.5)
        val ignoredLocked = lockedAmulet(ignoredParty, 666, 1, 0.5)
        for {
          updateHistory <- mkUpdateHistory()
          store = mkStore(updateHistory)
          _ <- MonadUtil.sequentialTraverse(Seq(amulet1, amulet2, ignoredAmulet)) { amulet =>
            ingestCreate(
              updateHistory,
              amulet,
              timestamp1.minusSeconds(10L),
              Seq(PartyId.tryFromProtoPrimitive(amulet.payload.owner), dsoParty),
            )
          }
          _ <- MonadUtil.sequentialTraverse(Seq(lockedAmulet1, lockedAmulet2, ignoredLocked)) {
            locked =>
              ingestCreate(
                updateHistory,
                locked,
                timestamp1.minusSeconds(10L),
                Seq(PartyId.tryFromProtoPrimitive(locked.payload.amulet.owner), dsoParty),
              )
          }
          _ <- store.insertNewSnapshot(nextTable, DefaultMigrationId, timestamp1)
          resultDso <- store.getHoldingsState(
            DefaultMigrationId,
            timestamp1,
            None,
            PageLimit.tryCreate(10),
            NonEmptyVector.of(dsoParty),
          )
          resultWanteds <- store.getHoldingsState(
            DefaultMigrationId,
            timestamp1,
            None,
            PageLimit.tryCreate(10),
            NonEmptyVector.of(wantedParty1, wantedParty2),
          )
        } yield {
          resultDso.createdEventsInPage should be(empty)
          resultWanteds.createdEventsInPage.map(_.event.getContractId).toSet should be(
            Set(amulet1, amulet2, lockedAmulet1, lockedAmulet2).map(_.contractId.contractId)
          )
        }
      }

      "lock holders don't see locked coins where they're not the owner" in {
        val owner = providerParty(1)
        val holder = providerParty(2)
        val amulet = lockedAmulet(owner, 10, 1L, 0.5)
        for {
          updateHistory <- mkUpdateHistory()
          store = mkStore(updateHistory)
          _ <- ingestCreate(
            updateHistory,
            amulet,
            timestamp1.minusSeconds(10L),
            Seq(owner, holder),
          )
          _ <- store.insertNewSnapshot(nextTable, DefaultMigrationId, timestamp1)
          resultOwner <- store.getHoldingsState(
            DefaultMigrationId,
            timestamp1,
            None,
            PageLimit.tryCreate(10),
            NonEmptyVector.of(owner),
          )
          resultHolder <- store.getHoldingsState(
            DefaultMigrationId,
            timestamp1,
            None,
            PageLimit.tryCreate(10),
            NonEmptyVector.of(holder),
          )
        } yield {
          resultHolder.createdEventsInPage should be(empty)
          resultOwner.createdEventsInPage.map(_.event.getContractId) should be(
            Seq(amulet.contractId.contractId)
          )
        }
      }

      "fail if too many contracts were returned by HardLimit" in {
        val owner = providerParty(1)
        val holder = providerParty(2)
        val amulet1 = lockedAmulet(owner, 10, 1L, 0.5)
        val amulet2 = lockedAmulet(owner, 10, 2L, 0.5)
        (for {
          updateHistory <- mkUpdateHistory()
          store = mkStore(updateHistory)
          _ <- ingestCreate(
            updateHistory,
            amulet1,
            timestamp1.minusSeconds(10L),
            Seq(owner, holder),
          )
          _ <- ingestCreate(
            updateHistory,
            amulet2,
            timestamp1.minusSeconds(10L),
            Seq(owner, holder),
          )
          _ <- store.insertNewSnapshot(nextTable, DefaultMigrationId, timestamp1)
          _ <- store.getHoldingsState(
            DefaultMigrationId,
            timestamp1,
            None,
            HardLimit.tryCreate(1),
            NonEmptyVector.of(owner),
          )
        } yield fail("should not get here, call should've failed")).failed.futureValue shouldBe a[
          StatusRuntimeException
        ]
      }

    }

    "getHoldingsSummary" should {

      "return the summary for the given parties in the given snapshot; computed as of provided round" in {
        val wantedParty1 = providerParty(1)
        val wantedParty2 = providerParty(2)
        val ignoredParty = providerParty(3)
        val amulets1 = (1 to 3).map(n => amulet(wantedParty1, 10, n.toLong, 1.0))
        val amulets2 = (1 to 3).map(n => amulet(wantedParty2, 20, n.toLong, 1.0))
        val ignoredAmulet = amulet(ignoredParty, 666, 1, 1.0)
        val lockedAmulets1 = (1 to 3).map(n => lockedAmulet(wantedParty1, 30, n.toLong, 0.5))
        val lockedAmulets2 = (1 to 3).map(n => lockedAmulet(wantedParty2, 40, n.toLong, 0.5))
        val ignoredLocked = lockedAmulet(ignoredParty, 666, 1, 0.5)
        for {
          updateHistory <- mkUpdateHistory()
          store = mkStore(updateHistory)
          _ <- MonadUtil.sequentialTraverse(amulets1 ++ amulets2 :+ ignoredAmulet) { amulet =>
            ingestCreate(
              updateHistory,
              amulet,
              timestamp1.minusSeconds(10L),
              Seq(PartyId.tryFromProtoPrimitive(amulet.payload.owner)),
            )
          }
          _ <- MonadUtil.sequentialTraverse(lockedAmulets1 ++ lockedAmulets2 :+ ignoredLocked) {
            locked =>
              ingestCreate(
                updateHistory,
                locked,
                timestamp1.minusSeconds(5L),
                Seq(PartyId.tryFromProtoPrimitive(locked.payload.amulet.owner)),
              )
          }
          _ <- store.insertNewSnapshot(nextTable, DefaultMigrationId, timestamp1)
          summaryAtRound0 <- store.getHoldingsSummary(
            DefaultMigrationId,
            timestamp1,
            NonEmptyVector.of(wantedParty1, wantedParty2),
            asOfRound = 0L,
          )
          summaryAtRound3 <- store.getHoldingsSummary(
            DefaultMigrationId,
            timestamp1,
            NonEmptyVector.of(wantedParty1, wantedParty2),
            asOfRound = 3L,
          )
          summaryAtRound10 <- store.getHoldingsSummary(
            DefaultMigrationId,
            timestamp1,
            NonEmptyVector.of(wantedParty1, wantedParty2),
            asOfRound = 10L,
          )
          summaryAtRound100 <- store.getHoldingsSummary(
            DefaultMigrationId,
            timestamp1,
            NonEmptyVector.of(wantedParty1, wantedParty2),
            asOfRound = 100L,
          )
        } yield {
          // asOfRound=0: coin totals are round-independent (relied on by the v1 endpoint
          // which hardcodes round 0). Fee-related fields become negative when
          // asOfRound < createdAtRound, but the v1 response never exposes them.
          summaryAtRound0.summaries.foreach { case (partyId, h0) =>
            val h3 = summaryAtRound3.summaries(partyId)
            h0.totalUnlockedCoin shouldBe h3.totalUnlockedCoin
            h0.totalLockedCoin shouldBe h3.totalLockedCoin
            h0.totalCoinHoldings shouldBe h3.totalCoinHoldings
            h0.accumulatedHoldingFeesUnlocked should be < BigDecimal(0)
            h0.accumulatedHoldingFeesLocked should be < BigDecimal(0)
          }
          summaryAtRound3 should be(
            AcsSnapshotStore.HoldingsSummaryResult(
              DefaultMigrationId,
              timestamp1,
              3L,
              Map(
                wantedParty1 -> HoldingsSummary(
                  totalUnlockedCoin = 10 * 3,
                  totalLockedCoin = 30 * 3,
                  totalCoinHoldings = 10 * 3 + 30 * 3,
                  accumulatedHoldingFeesUnlocked = 1.0 * 2 + 1.0 * 1,
                  accumulatedHoldingFeesLocked = 0.5 * 2 + 0.5 * 1,
                  accumulatedHoldingFeesTotal = 1.0 * 2 + 1.0 * 1 + 0.5 * 2 + 0.5 * 1,
                  totalAvailableCoin = (10 * 3) - (1.0 * 2 + 1.0 * 1),
                ),
                wantedParty2 -> HoldingsSummary(
                  totalUnlockedCoin = 20 * 3,
                  totalLockedCoin = 40 * 3,
                  totalCoinHoldings = 20 * 3 + 40 * 3,
                  accumulatedHoldingFeesUnlocked = 1.0 * 2 + 1.0 * 1,
                  accumulatedHoldingFeesLocked = 0.5 * 2 + 0.5 * 1,
                  accumulatedHoldingFeesTotal = 1.0 * 2 + 1.0 * 1 + 0.5 * 2 + 0.5 * 1,
                  totalAvailableCoin = (20 * 3) - (1.0 * 2 + 1.0 * 1),
                ),
              ),
            )
          )
          summaryAtRound10 should be(
            AcsSnapshotStore.HoldingsSummaryResult(
              DefaultMigrationId,
              timestamp1,
              10L,
              Map(
                wantedParty1 -> HoldingsSummary(
                  totalUnlockedCoin = 10 * 3,
                  totalLockedCoin = 30 * 3,
                  totalCoinHoldings = 10 * 3 + 30 * 3,
                  accumulatedHoldingFeesUnlocked = 1.0 * 9 + 1.0 * 8 + 1.0 * 7,
                  accumulatedHoldingFeesLocked = 0.5 * 9 + 0.5 * 8 + 0.5 * 7,
                  accumulatedHoldingFeesTotal =
                    1.0 * 9 + 1.0 * 8 + 1.0 * 7 + 0.5 * 9 + 0.5 * 8 + 0.5 * 7,
                  totalAvailableCoin = (10 * 3) - (1.0 * 9 + 1.0 * 8 + 1.0 * 7),
                ),
                wantedParty2 -> HoldingsSummary(
                  totalUnlockedCoin = 20 * 3,
                  totalLockedCoin = 40 * 3,
                  totalCoinHoldings = 20 * 3 + 40 * 3,
                  accumulatedHoldingFeesUnlocked = 1.0 * 9 + 1.0 * 8 + 1.0 * 7,
                  accumulatedHoldingFeesLocked = 0.5 * 9 + 0.5 * 8 + 0.5 * 7,
                  accumulatedHoldingFeesTotal =
                    1.0 * 9 + 1.0 * 8 + 1.0 * 7 + 0.5 * 9 + 0.5 * 8 + 0.5 * 7,
                  totalAvailableCoin = (20 * 3) - (1.0 * 9 + 1.0 * 8 + 1.0 * 7),
                ),
              ),
            )
          )
          summaryAtRound100 should be(
            AcsSnapshotStore.HoldingsSummaryResult(
              DefaultMigrationId,
              timestamp1,
              100L,
              Map(
                wantedParty1 -> HoldingsSummary(
                  totalUnlockedCoin = 10 * 3,
                  totalLockedCoin = 30 * 3,
                  totalCoinHoldings = 10 * 3 + 30 * 3,
                  accumulatedHoldingFeesUnlocked = 10 * 3,
                  accumulatedHoldingFeesLocked = 30 * 3,
                  accumulatedHoldingFeesTotal = 10 * 3 + 30 * 3,
                  totalAvailableCoin = 0,
                ),
                wantedParty2 -> HoldingsSummary(
                  totalUnlockedCoin = 20 * 3,
                  totalLockedCoin = 40 * 3,
                  totalCoinHoldings = 20 * 3 + 40 * 3,
                  accumulatedHoldingFeesUnlocked = 20 * 3,
                  accumulatedHoldingFeesLocked = 40 * 3,
                  accumulatedHoldingFeesTotal = 20 * 3 + 40 * 3,
                  totalAvailableCoin = 0,
                ),
              ),
            )
          )
        }
      }

      "return empty summaries for a party with no holdings" in {
        val partyWithHoldings = providerParty(1)
        val partyWithNoHoldings = providerParty(4)
        val amulet1 = amulet(partyWithHoldings, 10, 1L, 1.0)
        for {
          updateHistory <- mkUpdateHistory()
          store = mkStore(updateHistory)
          _ <- ingestCreate(
            updateHistory,
            amulet1,
            timestamp1.minusSeconds(10L),
            Seq(partyWithHoldings),
          )
          _ <- store.insertNewSnapshot(nextTable, DefaultMigrationId, timestamp1)
          summary <- store.getHoldingsSummary(
            DefaultMigrationId,
            timestamp1,
            NonEmptyVector.of(partyWithNoHoldings),
            asOfRound = 3L,
          )
        } yield {
          summary.summaries shouldBe empty
        }
      }

    }

    "amulet balance computation" should {
      "include the total balance of locked and unlocked amulets" in {
        val unlocked = (1 to 5).map(n =>
          amulet(providerParty(n), n, n.toLong, n) -> CantonTimestamp.Epoch.plusSeconds(1000L * n)
        )
        val locked = (1 to 5).map(n =>
          lockedAmulet(providerParty(n), n * 2, n.toLong, n) -> CantonTimestamp.Epoch.plusSeconds(
            2000L * n
          )
        )
        val illegalDsoUnlocked = amulet(providerParty(42), 42, 42L, 0.42, dso = providerParty(42))
        val illegalDsoLocked =
          lockedAmulet(providerParty(42), 42, 42L, 0.42, dso = providerParty(42))
        val snapshotTimestamp = CantonTimestamp.Epoch.plusSeconds(100_000L)

        for {
          updateHistory <- mkUpdateHistory()
          store = mkStore(updateHistory)
          _ <- MonadUtil.sequentialTraverse(unlocked) { case (amulet, timestamp) =>
            ingestCreate(
              updateHistory,
              amulet,
              timestamp,
              Seq(PartyId.tryFromProtoPrimitive(amulet.payload.owner), dsoParty),
            )
          }
          _ <- MonadUtil.sequentialTraverse(locked) { case (amulet, timestamp) =>
            ingestCreate(
              updateHistory,
              amulet,
              timestamp,
              Seq(PartyId.tryFromProtoPrimitive(amulet.payload.amulet.owner), dsoParty),
            )
          }
          _ <- ingestCreate(
            updateHistory,
            illegalDsoUnlocked,
            snapshotTimestamp.minusSeconds(2L),
            Seq(PartyId.tryFromProtoPrimitive(illegalDsoUnlocked.payload.dso)),
          )
          _ <- ingestCreate(
            updateHistory,
            illegalDsoLocked,
            snapshotTimestamp.minusSeconds(1L),
            Seq(PartyId.tryFromProtoPrimitive(illegalDsoLocked.payload.amulet.dso)),
          )
          _ <- store.insertNewSnapshot(nextTable, DefaultMigrationId, snapshotTimestamp)
          snapshotOpt <- store.lookupSnapshotAtOrBefore(domainMigrationId, snapshotTimestamp)
        } yield {
          val snapshot = snapshotOpt.valueOrFail("Snapshot not found")
          snapshot.unlockedAmuletBalance should be(
            Some(unlocked.map(_._1.payload.amount.initialAmount).map(BigDecimal(_)).sum)
          )
          snapshot.lockedAmuletBalance should be(
            Some(locked.map(_._1.payload.amulet.amount.initialAmount).map(BigDecimal(_)).sum)
          )
        }
      }

      "incrementally build balances" in {
        val unlocked = (1 to 10).map(n =>
          amulet(providerParty(n), n, n.toLong, n) -> CantonTimestamp.Epoch.plusSeconds(1000L * n)
        )
        val locked = (1 to 10).map(n =>
          lockedAmulet(providerParty(n), n * 2, n.toLong, n) -> CantonTimestamp.Epoch.plusSeconds(
            1000L * n
          )
        )

        for {
          updateHistory <- mkUpdateHistory()
          store = mkStore(updateHistory)
          _ <- ingestCreate(
            updateHistory,
            unlocked.head._1,
            unlocked.head._2,
            Seq(PartyId.tryFromProtoPrimitive(unlocked.head._1.payload.owner), dsoParty),
          )
          _ <- ingestCreate(
            updateHistory,
            locked.head._1,
            locked.head._2,
            Seq(PartyId.tryFromProtoPrimitive(locked.head._1.payload.amulet.owner), dsoParty),
          )
          _ <- MonadUtil.sequentialTraverse(unlocked.zip(locked).sliding(2).toList) {
            // per iteration:
            // - archive the previous amulet (first in the sliding list)
            // - create the next amulet (second in the sliding list)
            // - take a snapshot
            // - the balance should be that of the last amulet
            case (archiveUnlocked, archiveLocked) +: (createUnlocked, createLocked) +: _ =>
              for {
                _ <- ingestCreate(
                  updateHistory,
                  createUnlocked._1,
                  createUnlocked._2,
                  Seq(PartyId.tryFromProtoPrimitive(createUnlocked._1.payload.owner), dsoParty),
                )
                _ <- ingestArchive(
                  updateHistory,
                  archiveUnlocked._1,
                  archiveUnlocked._2.plusSeconds(1L),
                )
                _ <- ingestCreate(
                  updateHistory,
                  createLocked._1,
                  createLocked._2,
                  Seq(PartyId.tryFromProtoPrimitive(createLocked._1.payload.amulet.owner), dsoParty),
                )
                _ <- ingestArchive(
                  updateHistory,
                  archiveLocked._1,
                  archiveLocked._2.plusSeconds(1L),
                )
                // ensure everything we just did is included
                snapshotTimestamp = createUnlocked._2.plusSeconds(
                  1L
                )
                _ <- store.insertNewSnapshot(nextTable, DefaultMigrationId, snapshotTimestamp)
                snapshotOpt <- store.lookupSnapshotAtOrBefore(domainMigrationId, snapshotTimestamp)
              } yield {
                val snapshot = snapshotOpt.valueOrFail("Snapshot not found")
                snapshot.unlockedAmuletBalance should be(
                  Some(BigDecimal(createUnlocked._1.payload.amount.initialAmount))
                )
                snapshot.lockedAmuletBalance should be(
                  Some(BigDecimal(createLocked._1.payload.amulet.amount.initialAmount))
                )
              }
            case _ => fail("unreachable")
          }
          // for good measure, ingest more
          _ <- ingestCreate(
            updateHistory,
            amulet(providerParty(123), 123L, 123L, 0.1),
            CantonTimestamp.Epoch.plusSeconds(1000L * 123),
            Seq(providerParty(123), dsoParty),
          )
          _ <- store.insertNewSnapshot(nextTable, DefaultMigrationId, CantonTimestamp.now())
          snapshotOpt <- store.lookupSnapshotAtOrBefore(domainMigrationId, CantonTimestamp.now())
        } yield {
          val snapshot = snapshotOpt.valueOrFail("Snapshot not found")
          snapshot.unlockedAmuletBalance should be(
            Some(BigDecimal(unlocked.last._1.payload.amount.initialAmount) + 123)
          )
          // unchanged
          snapshot.lockedAmuletBalance should be(
            Some(BigDecimal(locked.last._1.payload.amulet.amount.initialAmount))
          )
        }
      }
    }

    "incremental snapshot generation" should {
      "return None when no snapshot is available" in {
        for {
          updateHistory <- mkUpdateHistory()
          store = mkStore(updateHistory)
          incrementalSnapshotN <- store.getIncrementalSnapshot(nextTable)
          incrementalSnapshotB <- store.getIncrementalSnapshot(
            AcsSnapshotStore.IncrementalAcsSnapshotTable.Backfill
          )
        } yield {
          incrementalSnapshotN should be(None)
          incrementalSnapshotB should be(None)
        }
      }

      "initialize from import updates" in {
        val c1 = amulet(providerParty(1), 1, 1, 0.1)
        val c2 = amulet(providerParty(1), 2, 2, 0.2)
        val c3 = amulet(providerParty(1), 3, 3, 0.3)
        for {
          updateHistory <- mkUpdateHistory()
          store = mkStore(updateHistory)

          _ <- ingestCreate(updateHistory, c1, CantonTimestamp.MinValue)
          _ <- ingestCreate(updateHistory, c2, CantonTimestamp.MinValue)
          _ <- ingestCreate(updateHistory, c3, timestamp1)

          snapshotRecordTime = timestamp1.minusSeconds(1L)
          _ <- store.initializeIncrementalSnapshotFromImportUpdates(
            nextTable,
            snapshotRecordTime,
            timestamp2,
            DefaultMigrationId,
          )
          incrementalSnapshotN <- store.getIncrementalSnapshot(
            nextTable
          )
          incrementalSnapshotB <- store.getIncrementalSnapshot(
            AcsSnapshotStore.IncrementalAcsSnapshotTable.Backfill
          )

        } yield {
          incrementalSnapshotB shouldBe None

          incrementalSnapshotN should not be empty
          incrementalSnapshotN.value.recordTime shouldBe snapshotRecordTime
          incrementalSnapshotN.value.migrationId shouldBe DefaultMigrationId
          incrementalSnapshotN.value.targetRecordTime shouldBe timestamp2
        }
      }

      "calculate two snapshots in a row" in {
        val party = providerParty(1)
        val c01 = amulet(party, 1, 1, 0.1)
        val c02 = amulet(party, 2, 2, 0.2)
        val cid01 = c01.contractId.contractId
        val cid02 = c02.contractId.contractId

        // Generate some artificial history with a mix of
        // creates, archives, and non-consuming exercises
        def ingestHistory(
            updateHistory: UpdateHistory,
            t: Long,
        ): Future[(Long, String)] = {
          val c1 = amulet(party, t, t, 0.1)
          val c2 = amulet(party, t, t, 0.1)
          logger.info(
            s"Ingesting 4 updates between T${t + 2} and T${t + 8}, adding contract ${c2.contractId.contractId} to the ACS"
          )
          for {
            // Transactions at even seconds so that it's easy to create timestamps in between
            _ <- ingestCreate(updateHistory, c1, timestamp1.plusSeconds(t + 2))
            _ <- ingestCreate(updateHistory, c2, timestamp1.plusSeconds(t + 4))
            _ <- ingestNonConsuming(updateHistory, c2, timestamp1.plusSeconds(t + 6))
            _ <- ingestArchive(updateHistory, c1, timestamp1.plusSeconds(t + 8))
          } yield (t * 8 + 8, c2.contractId.contractId)
        }

        for {
          updateHistoryM1 <- mkUpdateHistory(migrationId = 1L)
          storeM1 = mkStore(updateHistoryM1)

          _ <- clueF(s"Ingest some import updates")(for {
            _ <- ingestCreate(updateHistoryM1, c01, CantonTimestamp.MinValue)
            _ <- ingestCreate(updateHistoryM1, c02, CantonTimestamp.MinValue)
          } yield ())

          _ <- clueF(s"Snapshot A: start from import updates at T0")(
            storeM1.initializeIncrementalSnapshotFromImportUpdates(
              nextTable,
              recordTime = timestamp1,
              targetRecordTime = timestamp1.plusSeconds(9L),
              1L,
            )
          )

          cid1 <- clueF(
            "Snapshot A: ingest some history, then update the incremental snapshot"
          )(
            for {
              (_, cid1) <- ingestHistory(updateHistoryM1, 0L)
              snapshot <- storeM1.getIncrementalSnapshot(
                nextTable
              )
              _ <- storeM1.updateIncrementalSnapshot(
                nextTable,
                snapshot.value,
                // Note: there is no event at exactly T9
                timestamp1.plusSeconds(9L),
              )
            } yield cid1
          )

          _ <- clueF(s"Snapshot A: finalize snapshot at T9")(for {
            snapshot <- storeM1.getIncrementalSnapshot(
              nextTable
            )
            _ = snapshot.value.recordTime shouldBe timestamp1.plusSeconds(9L)
            _ <- storeM1.saveIncrementalSnapshot(
              nextTable,
              snapshot.value,
              nextSnapshotTargetRecordTime = timestamp1.plusSeconds(20L),
            )
            _ <- indexSnapshot(storeM1, snapshot.value.migrationId, snapshot.value.targetRecordTime)
          } yield ())

          _ <- clueF(s"Snapshot A: should return correct result at T9")(for {
            result <- storeM1.queryAcsSnapshot(
              1L,
              timestamp1.plusSeconds(9L),
              None,
              PageLimit.tryCreate(10),
              Seq.empty,
              Seq.empty,
            )
            _ = result.createdEventsInPage
              .map(_.event.getContractId) should contain theSameElementsInOrderAs Seq(
              cid01,
              cid02,
              cid1,
            )
          } yield ())

          cid2 <- clueF(
            "Snapshot B: ingest some history, then update the incremental snapshot"
          )(for {
            (_, cid2) <- ingestHistory(updateHistoryM1, 12L)
            snapshot <- storeM1.getIncrementalSnapshot(
              nextTable
            )
            _ <- storeM1.updateIncrementalSnapshot(
              nextTable,
              snapshot.value,
              // Note: there is an event at exactly T20
              timestamp1.plusSeconds(20L),
            )
          } yield cid2)

          _ <- clueF(s"Snapshot B: finalize snapshot at T20")(for {
            snapshot <- storeM1.getIncrementalSnapshot(
              nextTable
            )
            _ = snapshot.value.recordTime shouldBe timestamp1.plusSeconds(20L)
            _ <- storeM1.saveIncrementalSnapshot(
              nextTable,
              snapshot.value,
              nextSnapshotTargetRecordTime = timestamp1.plusSeconds(30L),
            )
            _ <- indexSnapshot(storeM1, snapshot.value.migrationId, snapshot.value.targetRecordTime)
          } yield ())

          _ <- clueF(s"Snapshot B: should return correct result at T20")(for {
            result <- storeM1.queryAcsSnapshot(
              1L,
              timestamp1.plusSeconds(20L),
              None,
              PageLimit.tryCreate(10),
              Seq.empty,
              Seq.empty,
            )
            _ = result.createdEventsInPage
              .map(_.event.getContractId) should contain theSameElementsInOrderAs Seq(
              cid01,
              cid02,
              cid1,
              cid2,
            )
          } yield ())

        } yield {
          succeed
        }
      }

      "delete snapshot" in {
        for {
          updateHistory <- mkUpdateHistory()
          store = mkStore(updateHistory)

          _ <- ingestCreate(updateHistory, amuletRules(), CantonTimestamp.MinValue)

          _ <- store.initializeIncrementalSnapshotFromImportUpdates(
            nextTable,
            timestamp2,
            timestamp3,
            DefaultMigrationId,
          )

          incrementalSnapshotBefore <- store.getIncrementalSnapshot(
            nextTable
          )

          _ <- store.deleteIncrementalSnapshot(
            nextTable,
            incrementalSnapshotBefore.value,
          )

          incrementalSnapshotAfter <- store.getIncrementalSnapshot(
            nextTable
          )
        } yield {
          incrementalSnapshotAfter shouldBe None
        }
      }
    }
  }
}

trait AcsSnapshotStoreTestHelpers
    extends StoreTestBase
    with HasExecutionContext
    with StoreErrors
    with HasActorSystem
    with SplicePostgresTest
    with AcsJdbcTypes
    with AcsTables {

  val nextTable: IncrementalAcsSnapshotTable

  protected val DefaultMigrationId = 0L
  protected val timestamp1 = CantonTimestamp.Epoch.plusSeconds(3600)
  protected val timestamp2 = CantonTimestamp.Epoch.plusSeconds(3600 * 2)
  protected val timestamp3 = CantonTimestamp.Epoch.plusSeconds(3600 * 3)
  protected val timestamp4 = CantonTimestamp.Epoch.plusSeconds(3600 * 4)
  protected val timestamps = Seq(timestamp1, timestamp2, timestamp3, timestamp4)

  protected def indexSnapshot(
      store: AcsSnapshotStore,
      migrationId: Long,
      snapshotRecordTime: CantonTimestamp,
  ) = for {
    snapshot <- store.lookupSnapshotAtOrBefore(
      migrationId,
      snapshotRecordTime,
    )
    _ <- snapshot match {
      case Some(snapshot: AcsSnapshot) =>
        store.indexSnapshotStakeholdersTable(snapshot)
      case Some(_) => Future.unit
      case None =>
        Future.failed(
          io.grpc.Status.FAILED_PRECONDITION
            .withDescription("This should've been just created")
            .asRuntimeException()
        )
    }
  } yield ()

  protected def mkUpdateHistory(
      migrationId: Long = DefaultMigrationId,
      participantId: String = "whatever",
      // Default to backfilling being always complete, to avoid unnecessary complexity in the tests
      backfillingRequired: BackfillingRequirement = BackfillingRequirement.BackfillingNotRequired,
      timeStart: CantonTimestamp = CantonTimestamp.Epoch,
      partitionRunwayDays: Int = 7,
      analyzableTimeWindowDuration: NonNegativeDuration = AnalyzableTimeWindowConfig.UnlimitedAtw,
  ): Future[UpdateHistory] = {
    for {
      kvStore <- ScanKeyValueStore(
        dsoParty,
        mkParticipantId(participantId),
        storage.underlying,
        loggerFactory,
      )
      updateHistory <- UpdateHistory.create(
        storage.underlying, // not under test
        migrationId,
        "update_history_acs_snapshot_test",
        StoreMemberId(mkParticipantId(participantId)),
        dsoParty,
        backfillingRequired,
        internedStringStore(storage),
        kvStore,
        analyzableTimeWindowDuration = analyzableTimeWindowDuration,
        loggerFactory,
        enableImportUpdateBackfill = true,
        HistoryMetrics(NoOpMetricsFactory, migrationId),
        clock,
      )
      _ <- updateHistory.ingestionSink.initialize(mockLedgerConnection())
      _ <- UpdateHistoryTestBase.createUpdateHistoryPartitions(
        updateHistory,
        timeStart,
        partitionRunwayDays,
      )
    } yield updateHistory
  }

  protected def mkStore(
      updateHistory: UpdateHistory,
      dsoPartyForStore: PartyId = dsoParty,
      migrationId: Long = DefaultMigrationId,
  ): AcsSnapshotStore = {
    new AcsSnapshotStore(
      // we're guaranteed to only execute the insert once (in the context of AcsSnapshotTrigger),
      // and the insert query is already complicated enough as-is, so I'm not gonna make it worse just for tests.
      storage.underlying,
      updateHistory,
      dsoPartyForStore,
      migrationId,
      loggerFactory,
    )
  }

  protected def ingestCreate[TCid <: ContractId[T], T](
      updateHistory: UpdateHistory,
      create: Contract[TCid, T],
      recordTime: CantonTimestamp,
      signatories: Seq[PartyId] = Seq(dsoParty),
  ): Future[TransactionTreeUpdate] = {
    val update = TransactionTreeUpdate(
      mkCreateTx(
        nextOffset(),
        Seq(create.copy(createdAt = recordTime.toInstant).asInstanceOf[Contract[TCid, T]]),
        Instant.now(),
        signatories,
        dummyDomain,
        "acs-snapshot-store-test",
        recordTime.toInstant,
      )
    )
    for {
      _ <- updateHistory.ingestionSink.ingestUpdate(dummyDomain, update)
      _ <-
        if (recordTime == CantonTimestamp.MinValue)
          UpdateHistoryTestBase.moveToLegacyTables(
            storage.underlying,
            updateHistory.historyId,
            CantonTimestamp.MinValue.immediateSuccessor,
          )
        else Future.unit
    } yield update
  }

  protected def ingestArchive[TCid <: ContractId[T], T](
      updateHistory: UpdateHistory,
      archive: Contract[TCid, T],
      recordTime: CantonTimestamp,
  ): Future[Unit] = {
    updateHistory.ingestionSink.ingestUpdate(
      dummyDomain,
      TransactionTreeUpdate(
        mkTx(
          nextOffset(),
          Seq(toArchivedEvent(archive)),
          dummyDomain,
          recordTime = recordTime.toInstant,
        )
      ),
    )
  }

  protected def ingestNonConsuming[TCid <: ContractId[T], T](
      updateHistory: UpdateHistory,
      contract: Contract[TCid, T],
      recordTime: CantonTimestamp,
  ): Future[Unit] = {
    updateHistory.ingestionSink.ingestUpdate(
      dummyDomain,
      TransactionTreeUpdate(
        mkTx(
          nextOffset(),
          Seq(
            exercisedEvent(
              contractId = contract.contractId.contractId,
              templateId = contract.identifier,
              interfaceId = None,
              choice = "nonConsumingChoice",
              consuming = false,
              argument = damlUnit.getInstance(),
              result = damlUnit.getInstance(),
            )
          ),
          dummyDomain,
          recordTime = recordTime.toInstant,
        )
      ),
    )
  }

  protected def ingestAcs[TCid <: ContractId[T], T](
      updateHistory: UpdateHistory,
      acs: Seq[Contract[TCid, T]],
  ): Future[Unit] = {
    MonadUtil
      .sequentialTraverse(acs) { contract =>
        ingestCreate(updateHistory, contract, recordTime = CantonTimestamp.MinValue)
      }
      .map(_ => ())
  }

  protected def queryAll(
      store: AcsSnapshotStore,
      timestamp: CantonTimestamp,
      migrationId: Long = DefaultMigrationId,
  ): Future[AcsSnapshotStore.QueryAcsSnapshotResult] = {
    store.queryAcsSnapshot(
      migrationId,
      timestamp,
      None,
      PageLimit.tryCreate(1000),
      Seq.empty,
      Seq.empty,
    )
  }

  override protected def cleanDb(
      storage: DbStorage
  )(implicit traceContext: TraceContext): FutureUnlessShutdown[?] =
    for {
      _ <- resetAllAppTables(storage)
    } yield ()

  override def beforeEach(): Unit = {
    import storage.api.jdbcProfile.api.*
    super.beforeEach()
    scala.concurrent.Await.result(
      storage.queryAndUpdate(
        for {
          dynamicAcsSnapshotTables <- sql"""
              select tablename
              from pg_tables
              where schemaname = current_schema()
                and (
                  tablename like 'acs_snapshot_creates_v1%'
                  or tablename like 'acs_snapshot_stakeholders_v1%'
                )
                and tablename not in (
                  'acs_snapshot_creates_v1_template',
                  'acs_snapshot_stakeholders_v1_template'
                )
            """.as[String]
          _ <- DBIO.sequence(
            dynamicAcsSnapshotTables.map { tableName =>
              logger.info(s"Dropping table $tableName")
              sqlu"drop table if exists #$tableName cascade"
            }
          )
        } yield (),
        "dropDynamicAcsSnapshotTables",
      ),
      scala.concurrent.duration.Duration("10s"),
    )
  }
}

class AcsSnapshotStoreTest extends AcsSnapshotStoreTests {
  override val nextTable: IncrementalAcsSnapshotTable = IncrementalAcsSnapshotTable.NextV2

  "produce the same snapshots across the cutover to partitioned tables" in {
    val acs = Seq(openMiningRound(dsoParty, 0L, 1.0), openMiningRound(dsoParty, 1L, 1.0))
    val c1 = openMiningRound(dsoParty, 2L, 1.0)
    val c2 = openMiningRound(dsoParty, 3L, 1.0)
    val c3 = openMiningRound(dsoParty, 4L, 1.0)
    val snapshotTimes = Seq(timestamp1, timestamp2, timestamp3)

    def computeSnapshots(store: AcsSnapshotStore) =
      MonadUtil.sequentialTraverse(snapshotTimes) { t =>
        store.insertNewSnapshot(nextTable, DefaultMigrationId, t)
      }

    def readSnapshots(store: AcsSnapshotStore) =
      MonadUtil.sequentialTraverse(snapshotTimes) { t =>
        queryAll(store, t).map(_.createdEventsInPage)
      }

    for {
      updateHistory <- mkUpdateHistory()
      store = mkStore(updateHistory)
      _ <- ingestAcs(updateHistory, acs)
      _ <- ingestCreate(updateHistory, c1, timestamp1.minusSeconds(10L))
      _ <- ingestCreate(updateHistory, c2, timestamp1.minusSeconds(5L))
      _ <- ingestArchive(updateHistory, acs(1), timestamp2.minusSeconds(20L))
      _ <- ingestCreate(updateHistory, c3, timestamp2.minusSeconds(5L))
      _ <- ingestArchive(updateHistory, c1, timestamp3.minusSeconds(5L))

      _ <- computeSnapshots(store)
      uncut <- readSnapshots(store)
      snapshots <- MonadUtil.sequentialTraverse(snapshotTimes)(t =>
        store.lookupSnapshotAtOrBefore(DefaultMigrationId, t)
      )
      _ <- MonadUtil.sequentialTraverse(snapshots.flatten)(store.deleteSnapshot)

      _ <- UpdateHistoryTestBase.moveToLegacyTables(
        storage.underlying,
        updateHistory.historyId,
        timestamp2.minusSeconds(10L),
      )
      _ <- UpdateHistoryTestBase.forgetLastLegacyRecordTime(
        storage.underlying,
        updateHistory.historyId,
      )
      cutUpdateHistory <- mkUpdateHistory()
      cutStore = mkStore(cutUpdateHistory)
      _ <- computeSnapshots(cutStore)
      cut <- readSnapshots(cutStore)
    } yield {
      cutUpdateHistory.lastLegacyRecordTime should not be empty
      uncut.map(_.map(_.event.getContractId)) shouldBe Seq(
        acs ++ Seq(c1, c2),
        Seq(acs(0), c1, c2, c3),
        Seq(acs(0), c2, c3),
      ).map(_.map(_.contractId.contractId))
      cut shouldBe uncut
    }
  }

  "read a legacy snapshot and continue it incrementally across the cutover" in {
    val acs = Seq(openMiningRound(dsoParty, 0L, 1.0), openMiningRound(dsoParty, 1L, 1.0))
    val c1 = openMiningRound(dsoParty, 2L, 1.0)
    val c2 = openMiningRound(dsoParty, 3L, 1.0)
    val c3 = openMiningRound(dsoParty, 4L, 1.0)
    val snapshotTimes = Seq(timestamp1, timestamp2, timestamp3)

    def continueSnapshots(store: AcsSnapshotStore) =
      for {
        first <- store.lookupSnapshotAtOrBefore(DefaultMigrationId, timestamp1)
        leftover <- store.getIncrementalSnapshot(nextTable)
        _ <- leftover.fold(Future.unit)(store.deleteIncrementalSnapshot(nextTable, _))
        _ <- store.initializeIncrementalSnapshot(nextTable, first.value, timestamp2)
        _ <- MonadUtil.sequentialTraverse(
          Seq(timestamp2 -> timestamp3, timestamp3 -> timestamp4)
        ) { case (target, next) =>
          for {
            snapshot <- store.getIncrementalSnapshot(nextTable)
            _ <- store.updateIncrementalSnapshot(nextTable, snapshot.value, target)
            updated <- store.getIncrementalSnapshot(nextTable)
            _ <- store.saveIncrementalSnapshot(nextTable, updated.value, next)
            _ <- indexSnapshot(store, DefaultMigrationId, target)
          } yield ()
        }
        incremental <- store.getIncrementalSnapshot(nextTable)
        _ <- store.deleteIncrementalSnapshot(nextTable, incremental.value)
      } yield ()

    def readSnapshots(store: AcsSnapshotStore) =
      MonadUtil.sequentialTraverse(snapshotTimes) { t =>
        queryAll(store, t).map(_.createdEventsInPage)
      }

    for {
      updateHistory <- mkUpdateHistory()
      _ <- ingestAcs(updateHistory, acs)
      _ <- ingestCreate(updateHistory, c1, timestamp1.minusSeconds(10L))
      _ <- ingestCreate(updateHistory, c2, timestamp1.minusSeconds(5L))
      _ <- ingestArchive(updateHistory, acs(1), timestamp2.minusSeconds(20L))
      _ <- ingestCreate(updateHistory, c3, timestamp2.minusSeconds(5L))
      _ <- ingestArchive(updateHistory, c1, timestamp3.minusSeconds(5L))

      _ <- UpdateHistoryTestBase.moveToLegacyTables(
        storage.underlying,
        updateHistory.historyId,
        timestamp1.immediateSuccessor,
      )
      _ <- UpdateHistoryTestBase.forgetLastLegacyRecordTime(
        storage.underlying,
        updateHistory.historyId,
      )
      legacyUpdateHistory <- mkUpdateHistory()
      store = mkStore(legacyUpdateHistory)
      _ <- store.insertNewSnapshot(
        IncrementalAcsSnapshotTable.Next,
        DefaultMigrationId,
        timestamp1,
      )
      _ <- continueSnapshots(store)
      uncut <- readSnapshots(store)
      continued <- MonadUtil.sequentialTraverse(Seq(timestamp2, timestamp3))(t =>
        store.lookupSnapshotAtOrBefore(DefaultMigrationId, t)
      )
      _ <- MonadUtil.sequentialTraverse(continued.flatten)(store.deleteSnapshot)

      _ <- UpdateHistoryTestBase.moveToLegacyTables(
        storage.underlying,
        updateHistory.historyId,
        timestamp2.minusSeconds(10L),
      )
      _ <- UpdateHistoryTestBase.forgetLastLegacyRecordTime(
        storage.underlying,
        updateHistory.historyId,
      )
      cutUpdateHistory <- mkUpdateHistory()
      cutStore = mkStore(cutUpdateHistory)
      _ <- continueSnapshots(cutStore)
      cut <- readSnapshots(cutStore)
    } yield {
      cutUpdateHistory.lastLegacyRecordTime should not be empty
      uncut.map(_.map(_.event.getContractId)) shouldBe Seq(
        acs ++ Seq(c1, c2),
        Seq(acs(0), c1, c2, c3),
        Seq(acs(0), c2, c3),
      ).map(_.map(_.contractId.contractId))
      cut shouldBe uncut
    }
  }

  "seed an incremental snapshot from a bulk ACS snapshot and roll it forward as the peer that wrote it" in {
    val acs = Seq(openMiningRound(dsoParty, 0L, 1.0), openMiningRound(dsoParty, 1L, 1.0))
    val held = amulet(providerParty(1), 10, 1L, 1.0)
    val c1 = openMiningRound(dsoParty, 2L, 1.0)
    val c2 = openMiningRound(dsoParty, 3L, 1.0)
    val encodings =
      ScanHttpEncodings.fromDamlValueEncoding(
        ScanStorageConfig.Encoding.ProtobufJson.damlValueEncoding
      )

    def bulkLines(store: AcsSnapshotStore, at: CantonTimestamp) =
      queryAll(store, at).map(_.createdEventsInPage.map { e =>
        encodings.javaToHttpActiveContract(e.eventId, e.recordTime, e.event).asJson.noSpacesSortKeys
      })

    def contractIds(store: AcsSnapshotStore, at: CantonTimestamp) =
      queryAll(store, at).map(_.createdEventsInPage.map(_.event.getContractId))

    def rollForward(history: UpdateHistory) =
      for {
        _ <- ingestArchive(history, acs(1), timestamp2.minusSeconds(20L))
        _ <- ingestCreate(history, c2, timestamp2.minusSeconds(5L))
      } yield ()

    for {
      peerHistory <- mkUpdateHistory()
      peer = mkStore(peerHistory)
      _ <- ingestAcs(peerHistory, acs)
      _ <- ingestCreate(
        peerHistory,
        held,
        timestamp1.minusSeconds(10L),
        Seq(providerParty(1), dsoParty),
      )
      _ <- ingestCreate(peerHistory, c1, timestamp1.minusSeconds(5L))
      _ <- peer.insertNewSnapshot(nextTable, DefaultMigrationId, timestamp1)
      _ <- indexSnapshot(peer, DefaultMigrationId, timestamp1)
      lines <- bulkLines(peer, timestamp1)
      peerSnapshot <- peer.lookupSnapshotAtOrBefore(DefaultMigrationId, timestamp1)

      joinerHistory <- mkUpdateHistory(participantId = "joiner")
      joiner = mkStore(joinerHistory)
      seeded <- joiner.initializeIncrementalSnapshotForSeed(
        nextTable,
        timestamp1,
        DefaultMigrationId,
      )
      seededAgain <- joiner.initializeIncrementalSnapshotForSeed(
        nextTable,
        timestamp1,
        DefaultMigrationId,
      )
      seededElsewhere <- joiner
        .initializeIncrementalSnapshotForSeed(nextTable, timestamp2, DefaultMigrationId)
        .failed
      seedContracts = lines.map(line =>
        AcsSnapshotSeed.seedContract(
          io.circe.parser.decode[ActiveContract](line).valueOrFail("decode")
        )
      )
      insertedFirst <- joiner.insertSeedContracts(seeded, seedContracts.take(2))
      inserted <- joiner.insertSeedContracts(seeded, seedContracts)
      _ <- joiner.saveIncrementalSnapshot(nextTable, seeded, timestamp2)
      _ <- indexSnapshot(joiner, DefaultMigrationId, timestamp1)
      joinerLines <- bulkLines(joiner, timestamp1)
      joinerSnapshot <- joiner.lookupSnapshotAtOrBefore(DefaultMigrationId, timestamp1)

      _ <- rollForward(peerHistory)
      _ <- peer.insertNewSnapshot(nextTable, DefaultMigrationId, timestamp2)
      _ <- indexSnapshot(peer, DefaultMigrationId, timestamp2)
      _ <- rollForward(joinerHistory)
      incremental <- joiner.getIncrementalSnapshot(nextTable)
      _ <- joiner.updateIncrementalSnapshot(nextTable, incremental.value, timestamp2)
      updated <- joiner.getIncrementalSnapshot(nextTable)
      _ <- joiner.saveIncrementalSnapshot(nextTable, updated.value, timestamp3)
      _ <- indexSnapshot(joiner, DefaultMigrationId, timestamp2)
      peerAt2 <- contractIds(peer, timestamp2)
      joinerAt2 <- contractIds(joiner, timestamp2)
    } yield {
      seededAgain shouldBe seeded
      seededElsewhere shouldBe an[IllegalStateException]
      lines should have size (acs.size + 2).toLong
      insertedFirst shouldBe 2
      inserted shouldBe lines.size - 2
      joinerLines shouldBe lines
      joinerSnapshot.value.unlockedAmuletBalance shouldBe peerSnapshot.value.unlockedAmuletBalance
      joinerSnapshot.value.unlockedAmuletBalance shouldBe Some(BigDecimal(10))
      joinerSnapshot.value.lockedAmuletBalance shouldBe peerSnapshot.value.lockedAmuletBalance
      peerAt2 should contain theSameElementsAs Seq(acs(0), held, c1, c2).map(
        _.contractId.contractId
      )
      joinerAt2 shouldBe peerAt2
    }
  }

  "snapshot pruning" should {

    "drop the snapshots before the analyzable time window, except the bulk storage ones" in {
      val day = CantonTimestamp.Epoch add 1.day
      val dailyBefore = day
      val threeHourly = Seq(day add 3.hours, day add 6.hours)
      val insideAtw = day add 1.day
      val startAtw = day add 12.hours
      for {
        updateHistory <- mkUpdateHistory()
        store = mkStore(updateHistory)
        otherHistory <- mkUpdateHistory(participantId = "other")
        otherStore = mkStore(otherHistory)
        _ <- MonadUtil.sequentialTraverse(dailyBefore +: threeHourly :+ insideAtw) { timestamp =>
          for {
            _ <- ingestCreate(
              updateHistory,
              openMiningRound(dsoParty, 0L, 1.0),
              timestamp.minusSeconds(1L),
            )
            _ <- store.insertNewSnapshot(nextTable, DefaultMigrationId, timestamp)
          } yield ()
        }
        _ <- ingestCreate(
          otherHistory,
          openMiningRound(dsoParty, 0L, 1.0),
          threeHourly.head.minusSeconds(1L),
        )
        _ <- otherStore.insertNewSnapshot(nextTable, DefaultMigrationId, threeHourly.head)
        beforeAtw <- store.lookupSnapshotsBefore(startAtw)
        prunable = PruneAcsSnapshotsTrigger.prunable(beforeAtw, scanStorageConfigV1)
        _ <- MonadUtil.sequentialTraverse(prunable)(store.deleteSnapshot(_))
        remaining <- store.lookupSnapshotsBefore(CantonTimestamp.MaxValue)
        otherRemaining <- otherStore.lookupSnapshotsBefore(CantonTimestamp.MaxValue)
      } yield {
        (
          beforeAtw.map(_.snapshotRecordTime) shouldBe (dailyBefore +: threeHourly)
        ) withClue "snapshots before the analyzable time window"
        (
          prunable.map(_.snapshotRecordTime) shouldBe threeHourly
        ) withClue "prunable snapshots"
        (
          remaining.map(_.snapshotRecordTime) shouldBe Seq(dailyBefore, insideAtw)
        ) withClue "snapshots left after pruning"
        (
          otherRemaining.map(_.snapshotRecordTime) shouldBe Seq(threeHourly.head)
        ) withClue "snapshots of another history"
      }
    }
  }

  "initialize from legacy snapshot" in {
    val c1 = amuletRules()
    val c2 = amulet(providerParty(2), 1, 1L, 0.1)
    val c3 = amulet(providerParty(3), 1, 1L, 0.1)

    for {
      ingestingUpdateHistory <- mkUpdateHistory()
      _ <- ingestCreate(
        ingestingUpdateHistory,
        c1,
        timestamp1.minusSeconds(3L),
      )
      _ <- ingestCreate(
        ingestingUpdateHistory,
        c2,
        timestamp1.minusSeconds(2L),
      )
      _ <- ingestCreate(
        ingestingUpdateHistory,
        c3,
        timestamp1.minusSeconds(1L),
      )
      _ <- UpdateHistoryTestBase.moveToLegacyTables(
        storage.underlying,
        ingestingUpdateHistory.historyId,
        timestamp1.immediateSuccessor,
      )
      _ <- UpdateHistoryTestBase.forgetLastLegacyRecordTime(
        storage.underlying,
        ingestingUpdateHistory.historyId,
      )
      updateHistory <- mkUpdateHistory()
      store = mkStore(updateHistory)

      snapshot1 <- clueF(s"Create non-incremental snapshot")(for {
        _ <- store.insertNewSnapshot(
          IncrementalAcsSnapshotTable.Next,
          DefaultMigrationId,
          timestamp1,
        )
        snapshot1 <- store.lookupSnapshotAtOrBefore(
          DefaultMigrationId,
          CantonTimestamp.MaxValue,
        )
      } yield snapshot1)

      _ <- store.initializeIncrementalSnapshot(
        nextTable,
        snapshot1.value,
        timestamp2,
      )

      incrementalSnapshotN <- store.getIncrementalSnapshot(
        nextTable
      )
      incrementalSnapshotB <- store.getIncrementalSnapshot(
        AcsSnapshotStore.IncrementalAcsSnapshotTable.Backfill
      )

      _ <- clueF(s"Update snapshot")(for {
        snapshot <- store.getIncrementalSnapshot(
          nextTable
        )
        _ <- store.updateIncrementalSnapshot(
          nextTable,
          snapshot.value,
          timestamp2,
        )
      } yield ())

      _ <- clueF(s"Save snapshot")(for {
        snapshot <- store.getIncrementalSnapshot(
          nextTable
        )
        _ <- store.saveIncrementalSnapshot(
          nextTable,
          snapshot.value,
          nextSnapshotTargetRecordTime = timestamp3,
        )
        _ <- indexSnapshot(store, snapshot.value.migrationId, snapshot.value.targetRecordTime)
      } yield ())

      snapshotContent <- store.queryAcsSnapshot(
        DefaultMigrationId,
        timestamp2,
        None,
        PageLimit.tryCreate(10),
        Seq.empty,
        Seq.empty,
      )
    } yield {
      incrementalSnapshotB shouldBe None

      incrementalSnapshotN should not be empty
      snapshot1 should not be empty
      incrementalSnapshotN.value.recordTime shouldBe snapshot1.value.snapshotRecordTime
      incrementalSnapshotN.value.migrationId shouldBe snapshot1.value.migrationId
      incrementalSnapshotN.value.targetRecordTime shouldBe timestamp2

      snapshotContent.createdEventsInPage.map(
        _.event.getContractId
      ) should contain theSameElementsInOrderAs Seq(c1, c2, c3).map(_.contractId.contractId)
    }
  }

  "idempotently index the stakeholders table" in {
    import storage.api.jdbcProfile.api.*

    for {
      updateHistory <- mkUpdateHistory()
      store = mkStore(updateHistory)
      _ <- ingestCreate(
        updateHistory,
        amuletRules(),
        timestamp1.minusSeconds(1L),
      )
      _ <- store.insertNewSnapshot(
        nextTable,
        DefaultMigrationId,
        timestamp1,
        // Index as part of this test
        shouldIndexSnapshot = false,
      )
      snapshotOpt <- store.lookupSnapshotAtOrBefore(
        migrationId = DefaultMigrationId,
        CantonTimestamp.MaxValue,
      )
      snapshot = snapshotOpt.valueOrFail("snapshot should've just been created")
      oldestUnindexedOpt <- store.lookupOldestUnindexedSnapshot()
      oldestUnindexed = oldestUnindexedOpt.valueOrFail("snapshot should be unindexed")
      _ = oldestUnindexed should be(snapshot)
      _ <- store.indexSnapshotStakeholdersTable(oldestUnindexed)
      expectedIndexNames = Set(
        AcsSnapshotStore.AcsSnapshotDDL.stakeholderIndexName(
          oldestUnindexed.historyId,
          oldestUnindexed.snapshotRecordTime,
        ),
        AcsSnapshotStore.AcsSnapshotDDL.stakeholderTemplateIdIndexName(
          oldestUnindexed.historyId,
          oldestUnindexed.snapshotRecordTime,
        ),
      )
      _ = expectedIndexNames should have size 2
      indexNames <- storage
        .query(
          sql"""
            select indexname
            from pg_indexes
            where schemaname = current_schema()
              and tablename = ${oldestUnindexed.stakeholdersTableName}
          """.as[String],
          "listAcsSnapshotStakeholderIndexes",
        )
        .toFuture
      oldestAfter <- store.lookupOldestUnindexedSnapshot()
      // idempotency check, shouldn't fail
      _ <- store.indexSnapshotStakeholdersTable(oldestUnindexed)
    } yield {
      indexNames.toSet should contain allElementsOf expectedIndexNames
      oldestAfter should be(None)
    }
  }

  "skip snapshots whose indexes are not created yet in lookupSnapshotAtOrBefore with onlyIndexed" in {
    for {
      updateHistory <- mkUpdateHistory()
      store = mkStore(updateHistory)
      _ <- ingestCreate(
        updateHistory,
        openMiningRound(dsoParty, 0L, 1.0),
        timestamp1.minusSeconds(1L),
      )
      _ <- store.insertNewSnapshot(nextTable, DefaultMigrationId, timestamp1)
      _ <- ingestCreate(
        updateHistory,
        openMiningRound(dsoParty, 1L, 1.0),
        timestamp2.minusSeconds(1L),
      )
      _ <- store.insertNewSnapshot(
        nextTable,
        DefaultMigrationId,
        timestamp2,
        shouldIndexSnapshot = false,
      )
      latest <- store.lookupSnapshotAtOrBefore(DefaultMigrationId, CantonTimestamp.MaxValue)
      latestIndexed <- store.lookupSnapshotAtOrBefore(
        DefaultMigrationId,
        CantonTimestamp.MaxValue,
        onlyIndexed = true,
      )
      _ <- indexSnapshot(store, DefaultMigrationId, timestamp2)
      latestIndexedAfterIndexing <- store.lookupSnapshotAtOrBefore(
        DefaultMigrationId,
        CantonTimestamp.MaxValue,
        onlyIndexed = true,
      )
    } yield {
      latest.map(_.snapshotRecordTime) should be(Some(timestamp2))
      latestIndexed.map(_.snapshotRecordTime) should be(Some(timestamp1))
      latestIndexedAfterIndexing.map(_.snapshotRecordTime) should be(Some(timestamp2))
    }
  }

  "not allow querying unindexed snapshots" in {
    for {
      updateHistory <- mkUpdateHistory()
      store = mkStore(updateHistory)
      _ <- ingestCreate(
        updateHistory,
        amuletRules(),
        timestamp1.minusSeconds(1L),
      )
      _ <- store.insertNewSnapshot(
        nextTable,
        DefaultMigrationId,
        timestamp1,
        // Index as part of this test
        shouldIndexSnapshot = false,
      )
      beforeIndex <- store
        .queryAcsSnapshot(
          DefaultMigrationId,
          timestamp1,
          None,
          PageLimit.tryCreate(10),
          Seq.empty,
          Seq.empty,
        )
        .failed
      _ <- indexSnapshot(store, DefaultMigrationId, timestamp1)
      afterIndex <- store.queryAcsSnapshot(
        DefaultMigrationId,
        timestamp1,
        None,
        PageLimit.tryCreate(10),
        Seq.empty,
        Seq.empty,
      )
    } yield {
      beforeIndex.getMessage should include("Failed to find ACS snapshot")
      afterIndex.createdEventsInPage should not be empty
    }
  }
}
