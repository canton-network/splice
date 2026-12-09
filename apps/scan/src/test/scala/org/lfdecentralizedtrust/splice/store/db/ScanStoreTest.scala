package org.lfdecentralizedtrust.splice.store.db

import org.lfdecentralizedtrust.splice.scan.store.ScanKeyValueStore
import cats.data.NonEmptyList
import com.daml.ledger.javaapi.data.{DamlRecord, Unit as damlUnit}
import com.daml.ledger.javaapi.data.codegen.ContractId
import com.daml.metrics.api.noop.NoOpMetricsFactory
import com.digitalasset.canton.concurrent.FutureSupervisor
import com.digitalasset.canton.crypto.Fingerprint
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.lifecycle.FutureUnlessShutdown
import com.digitalasset.canton.resource.DbStorage
import com.digitalasset.canton.topology.*
import com.digitalasset.canton.tracing.{NoReportingTracerProvider, TraceContext}
import com.digitalasset.canton.util.MonadUtil
import com.digitalasset.canton.{HasActorSystem, HasExecutionContext, SynchronizerAlias}
import org.lfdecentralizedtrust.splice.codegen.java.da.time.types.RelTime
import org.lfdecentralizedtrust.splice.codegen.java.splice
import org.lfdecentralizedtrust.splice.codegen.java.splice.amulet.{Amulet, Amulet_ExpireResult}
import org.lfdecentralizedtrust.splice.codegen.java.splice.amuletrules.{
  AmuletRules_BuyMemberTrafficResult,
  AmuletRules_MintResult,
}
import org.lfdecentralizedtrust.splice.codegen.java.splice.ans.AnsEntry
import org.lfdecentralizedtrust.splice.codegen.java.splice.amulet.dedicatedsynchronizer.{
  DedicatedSynchronizer,
  DedicatedSynchronizerConfig,
}
import org.lfdecentralizedtrust.splice.codegen.java.splice.decentralizedsynchronizer.MemberTraffic
import org.lfdecentralizedtrust.splice.codegen.java.splice.dso.decentralizedsynchronizer as decentralizedsynchronizerCodegen
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.{
  DsoRules,
  DsoRules_UpdateSvRewardWeight,
  Reason,
  Vote,
  VoteRequest,
}
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.actionrequiringconfirmation.ARC_DsoRules
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.dsorules_actionrequiringconfirmation.SRARC_UpdateSvRewardWeight
import org.lfdecentralizedtrust.splice.codegen.java.splice.types.Round
import org.lfdecentralizedtrust.splice.codegen.java.splice.validatorlicense.FaucetState
import org.lfdecentralizedtrust.splice.codegen.java.splice.{
  amulet as amuletCodegen,
  cometbft as cometbftCodegen,
  dsorules as dsorulesCodegen,
  round as roundCodegen,
}
import org.lfdecentralizedtrust.splice.environment.{DarResources, RetryProvider}
import org.lfdecentralizedtrust.splice.scan.admin.http.HttpTokenStandardTransferInstructionHandler
import org.lfdecentralizedtrust.splice.scan.store.db.{DbScanStore, DbScanStoreMetrics, ScanTables}
import org.lfdecentralizedtrust.splice.scan.store.*
import org.lfdecentralizedtrust.splice.store.MultiDomainAcsStore.ContractState.Assigned
import org.lfdecentralizedtrust.splice.store.UpdateHistory.BackfillingRequirement
import org.lfdecentralizedtrust.splice.store.events.DsoRulesCloseVoteRequest
import org.lfdecentralizedtrust.splice.store.*
import org.lfdecentralizedtrust.splice.util.SpliceUtil.damlDecimal
import org.lfdecentralizedtrust.splice.util.*

import io.circe.{Json, yaml}
import io.grpc.{Status, StatusRuntimeException}
import io.circe.syntax.*
import java.nio.file.{Files, Paths}
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.{Collections, Optional}
import scala.concurrent.Future
import scala.jdk.CollectionConverters.*
import scala.util.{Failure, Success}
import slick.jdbc.canton.ActionBasedSQLInterpolation.Implicits.actionBasedSQLInterpolationCanton
import org.lfdecentralizedtrust.splice.config.IngestionConfig
import org.lfdecentralizedtrust.splice.scan.config.AnalyzableTimeWindowConfig
import org.lfdecentralizedtrust.splice.store.MultiDomainAcsStore.IngestionSink.IngestionStart.{
  InitializeAcsAtLatestOffset,
  InitializeAcsAtOffset,
  ResumeAtOffset,
  UpdateHistoryInitAtLatestPrunedOffset,
}
import org.lfdecentralizedtrust.splice.store.db.AcsJdbcTypes.StoreMemberId
import org.lfdecentralizedtrust.tokenstandard.transferinstruction.v1

abstract class ScanStoreTest
    extends StoreTestBase
    with HasExecutionContext
    with StoreErrors
    with AmuletTransferUtil {

  "ScanStore" should {
    "getTotalPurchasedMemberTraffic" should {

      "return the sum over all traffic contracts for the member" in {
        val namespace = Namespace(Fingerprint.tryFromString(s"dummy"))
        val goodMember = ParticipantId(UniqueIdentifier.tryCreate("good", namespace))
        val badMember = MediatorId(UniqueIdentifier.tryCreate("bad", namespace))
        val goodContracts =
          (1 to 3).map(n => memberTraffic(goodMember, domainMigrationId, n.toLong))
        val badContracts =
          (4 to 6).map(n => memberTraffic(badMember, domainMigrationId, n.toLong)) ++
            (7 to 9).map(n => memberTraffic(goodMember, nextDomainMigrationId, n.toLong))
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(
            goodContracts ++ badContracts
          )(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          result <- store.getTotalPurchasedMemberTraffic(
            StoreMemberId(goodMember),
            dummyDomain,
          )
        } yield result shouldBe (1 to 3).sum.toLong
      }

      "skip a contract with an invalid synchronizer id" in {
        val namespace = Namespace(Fingerprint.tryFromString(s"dummy"))
        val member = ParticipantId(UniqueIdentifier.tryCreate("member", namespace))
        val invalidContract =
          memberTraffic(member, domainMigrationId, 1L, synchronizerId = "not-a-synchronizer-id")
        val goodContract = memberTraffic(member, domainMigrationId, 2L)
        for {
          store <- mkStore()
          // ingesting the invalid contract must not fail, so the good one is ingested after it
          _ <- MonadUtil.sequentialTraverse(
            Seq(invalidContract, goodContract)
          )(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          result <- store.getTotalPurchasedMemberTraffic(
            StoreMemberId(member),
            dummyDomain,
          )
        } yield result shouldBe 2L
      }

    }

    "lookupAmuletRules" should {

      "find the latest amulet rules" in {
        val cr = amuletRules()
        for {
          store <- mkStore()
          _ <- dummyDomain.create(cr)(store.multiDomainAcsStore)
        } yield {
          store
            .lookupAmuletRules()
            .futureValue
            .map(_.contract) should be(Some(cr))
        }
      }

    }

    "lookupAnsRules" should {
      "find the latest ANS rules" in {
        val cr = ansRules()
        for {
          store <- mkStore()
          _ <- dummyDomain.create(cr)(store.multiDomainAcsStore)
        } yield {
          store
            .lookupAnsRules()
            .futureValue
            .map(_.contract) should be(Some(cr))
        }
      }
    }

    "lookupDsoRules" should {
      "find the latest Dso rules" in {
        val sr = dsoRules(user1)
        for {
          store <- mkStore()
          _ <- dummyDomain.create(sr)(store.multiDomainAcsStore)
        } yield {
          store
            .lookupDsoRules()
            .futureValue
            .map(_.contract) should be(Some(sr))
        }
      }
    }

    "findFeaturedAppRight" should {

      "return the FeaturedAppRight of the wanted provider" in {
        val wanted = featuredAppRight(userParty(1))
        val unwanted = featuredAppRight(userParty(2))
        val expectedResult = Some(ContractWithState(wanted, Assigned(dummyDomain)))
        for {
          store <- mkStore()
          _ <- dummyDomain.create(wanted)(store.multiDomainAcsStore)
          _ <- dummyDomain.create(unwanted)(store.multiDomainAcsStore)
        } yield {
          store
            .lookupFeaturedAppRight(userParty(1))
            .futureValue should be(expectedResult)
        }
      }

      "return the newest FeaturedAppRight, breaking ties by contract id" in {
        val t1 = Instant.parse("2024-03-01T10:00:00Z")
        val t2 = t1.plusSeconds(1)
        val older = featuredAppRight(userParty(1), validContractId(1)).copy(createdAt = t1)
        val newerHighCid =
          featuredAppRight(userParty(1), validContractId(3)).copy(createdAt = t2)
        val newerLowCid =
          featuredAppRight(userParty(1), validContractId(2)).copy(createdAt = t2)
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(Seq(newerHighCid, older, newerLowCid))(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          result <- store.lookupFeaturedAppRight(userParty(1))
        } yield result.map(_.contract) shouldBe Some(newerLowCid)
      }
    }

    "listFeaturedAppRightsByProvider" should {

      "return the FeaturedAppRights of the wanted provider newest first, up to the limit" in {
        val base = Instant.parse("2024-03-01T10:00:00Z")
        val wanted = (1 to 3).map(i =>
          featuredAppRight(userParty(1)).copy(createdAt = base.plusSeconds(i.toLong))
        )
        val unwanted = featuredAppRight(userParty(2)).copy(createdAt = base.plusSeconds(10))
        val expected = wanted.reverse
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(wanted :+ unwanted)(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          all <- store.listFeaturedAppRightsByProvider(userParty(1), HardLimit.tryCreate(3))
          page <- store.listFeaturedAppRightsByProvider(userParty(1), PageLimit.tryCreate(2))
          hard <- loggerFactory.assertLogs(
            store.listFeaturedAppRightsByProvider(userParty(1), HardLimit.tryCreate(2)),
            _.warningMessage should include(
              "Size of the result exceeded the limit in listFeaturedAppRightsByProvider"
            ).and(include("Result size: 3. Limit: 2")),
          )
        } yield {
          all.map(_.contract) shouldBe expected
          page.map(_.contract) shouldBe expected.take(2)
          hard.map(_.contract) shouldBe expected.take(2)
        }
      }

      "break ties on creation time by contract id" in {
        val t1 = Instant.parse("2024-03-01T10:00:00Z")
        val t2 = t1.plusSeconds(1)
        val older = featuredAppRight(userParty(1), validContractId(1)).copy(createdAt = t1)
        val newerHighCid =
          featuredAppRight(userParty(1), validContractId(3)).copy(createdAt = t2)
        val newerLowCid =
          featuredAppRight(userParty(1), validContractId(2)).copy(createdAt = t2)
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(Seq(newerHighCid, older, newerLowCid))(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          all <- store.listFeaturedAppRightsByProvider(userParty(1), HardLimit.tryCreate(3))
        } yield all.map(_.contract) shouldBe Seq(newerLowCid, newerHighCid, older)
      }
    }

    "RewardCouponV2 ingestion" should {

      "ingest RewardCouponV2 of the DSO and make them retrievable by contract id" in {
        val coupon1 = rewardCouponV2(round = 1, provider = userParty(1))
        val coupon2 = rewardCouponV2(round = 2, provider = userParty(2))
        for {
          store <- mkStore()
          _ <- dummyDomain.create(coupon1)(store.multiDomainAcsStore)
          _ <- dummyDomain.create(coupon2)(store.multiDomainAcsStore)
          found <- store.multiDomainAcsStore.lookupContractsById(
            amuletCodegen.RewardCouponV2.COMPANION
          )(
            Seq(
              coupon1.contractId,
              coupon2.contractId,
              new amuletCodegen.RewardCouponV2.ContractId(nextCid()),
            )
          )
        } yield {
          found.map(_.contract.contractId.contractId) should contain theSameElementsAs Seq(
            coupon1.contractId.contractId,
            coupon2.contractId.contractId,
          )
        }
      }
    }

    testGovernanceLockIngestion(user1, dsoParty, userParty(2), () => mkStore())

    def testDsoScopedIngestion[C, TCid <: ContractId[T], T](
        companion: C,
        makeContract: PartyId => Contract[TCid, T],
    )(implicit companionClass: MultiDomainAcsStore.ContractCompanion[C, TCid, T]) = {
      val wanted = makeContract(dsoParty)
      val unwanted = makeContract(user1)
      for {
        store <- mkStore()
        _ <- MonadUtil.sequentialTraverse(Seq(wanted, unwanted))(
          dummyDomain.create(_)(store.multiDomainAcsStore)
        )
        result <- store.multiDomainAcsStore.listContracts(companion)
      } yield result.map(_.contractId) shouldBe Seq(wanted.contractId)
    }

    "ingest GovernanceLockTransfers of the DSO and skip those of other parties" in {
      testDsoScopedIngestion(
        splice.governancelock.transfer.GovernanceLockTransfer.COMPANION,
        dso => governanceLockTransfer(user1, userParty(2), time(2).toInstant, dso = dso),
      )
    }

    "ingest UnlockProposals of the DSO and skip those of other parties" in {
      testDsoScopedIngestion(
        splice.governancelock.unlock.UnlockProposal.COMPANION,
        dso => {
          val instant = time(2).toInstant
          unlockProposal(user1, 1, instant, NonEmptyList.one(user1), instant, dso = dso)
        },
      )
    }

    "ingest WithdrawVestedFundsProposals of the DSO and skip those of other parties" in {
      testDsoScopedIngestion(
        splice.governancelock.withdraw.WithdrawVestedFundsProposal.COMPANION,
        dso => {
          val instant = time(2).toInstant
          withdrawVestedFundsProposal(user1, instant, NonEmptyList.one(user1), instant, dso = dso)
        },
      )
    }

    "listGovernanceLocksByKey" should {
      val owner = userParty(1)
      val sv1 = new splice.governancelock.governancelockkind.GLK_SuperValidatorRightsOwner("sv1")
      val vestingEndTime = Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.MICROS)

      def keyOf(
          lock: Contract[?, splice.governancelock.GovernanceLock]
      ): splice.governancelock.GovernanceLockKey =
        new splice.governancelock.GovernanceLockKey(
          lock.payload.dso,
          lock.payload.owner,
          lock.payload.specification,
        )

      def listByKey(store: ScanStore, key: splice.governancelock.GovernanceLockKey, limit: Int) =
        store
          .listGovernanceLocksByKey(key, PageLimit.tryCreate(limit))
          .futureValue
          .map(_.contract.contractId)

      "return exactly the locks with the key, largest amount first" in {
        val smallFull = governanceLock(owner, amount = BigDecimal(10), kind = sv1)
        val largeFull = governanceLock(owner, amount = BigDecimal(40), kind = sv1)
        val vesting =
          governanceLock(owner, BigDecimal(20), kind = sv1, vestingEndTime = Some(vestingEndTime))
        val vestingLaterEndTime = governanceLock(
          owner,
          BigDecimal(20),
          kind = sv1,
          vestingEndTime = Some(vestingEndTime.plusSeconds(1)),
        )
        val faLock = governanceLock(
          owner,
          BigDecimal(20),
          kind = new splice.governancelock.governancelockkind.GLK_FeaturedApp(
            userParty(2).toProtoPrimitive
          ),
        )
        val others = Seq(
          governanceLock(userParty(3), BigDecimal(20), kind = sv1),
          governanceLock(
            owner,
            BigDecimal(20),
            kind = new splice.governancelock.governancelockkind.GLK_SuperValidatorRightsOwner(
              "sv2"
            ),
          ),
          governanceLock(
            owner,
            BigDecimal(20),
            kind = new splice.governancelock.governancelockkind.GLK_ProvisionalFeaturedApp(
              userParty(2).toProtoPrimitive
            ),
          ),
          governanceLock(
            owner,
            BigDecimal(20),
            kind = sv1,
            vestingEndTime = Some(vestingEndTime),
            vestingPeriod = new RelTime(2_000_000),
          ),
        )
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(
            Seq(smallFull, largeFull, vesting, vestingLaterEndTime, faLock) ++
              others
          )(dummyDomain.create(_)(store.multiDomainAcsStore))
        } yield {
          listByKey(store, keyOf(smallFull), 10) shouldBe
            Seq(largeFull.contractId, smallFull.contractId)
          listByKey(store, keyOf(vesting), 10) shouldBe Seq(vesting.contractId)
          listByKey(store, keyOf(vestingLaterEndTime), 10) shouldBe
            Seq(vestingLaterEndTime.contractId)
          listByKey(store, keyOf(faLock), 10) shouldBe Seq(faLock.contractId)
        }
      }

      "return at most limit locks, the largest ones" in {
        val locks = Seq(10, 30, 20).map(amount =>
          governanceLock(owner, amount = BigDecimal(amount), kind = sv1)
        )
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(locks)(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
        } yield {
          listByKey(store, keyOf(locks(0)), 2) shouldBe Seq(locks(1), locks(2)).map(_.contractId)
        }
      }
    }

    def mkTransferInstructionHandler(store: ScanStore) =
      new HttpTokenStandardTransferInstructionHandler(
        store,
        ChoiceContextContractFetcher.createStoreWithLedgerFallback(
          ChoiceContextContractFetcher.StoreContractFetcherWithLedgerFallbackConfig(
            enabled = false
          ),
          store,
          mockLedgerConnection(),
          clock,
          loggerFactory,
        ),
        clock,
        loggerFactory,
      )(parallelExecutionContext, NoReportingTracerProvider.tracer)

    // The AmuletRules and open rounds that every transfer choice context includes
    def ingestTransferContext(store: ScanStore): Future[Unit] =
      for {
        _ <- dummyDomain.create(amuletRules())(store.multiDomainAcsStore)
        _ <- MonadUtil.sequentialTraverse((0L to 2L).toList)(round =>
          dummyDomain.create(openMiningRound(dsoParty, round, 1.0, opensAt = Instant.EPOCH))(
            store.multiDomainAcsStore
          )
        )
      } yield ()

    def ingestLockedAmuletIf(
        ingest: Boolean,
        locked: Contract[splice.amulet.LockedAmulet.ContractId, splice.amulet.LockedAmulet],
    )(store: ScanStore): Future[Unit] =
      if (ingest) dummyDomain.create(locked)(store.multiDomainAcsStore).map(_ => ())
      else Future.unit

    "UnlockProposal accept context" should {
      val owner = userParty(1)
      val controller = userParty(2)
      val unlockControllers = Some(Seq(Seq(controller)))

      // A custom unlock controller, not the lock owner, proposes the unlock,
      // so accepting it needs the owner's LockedAmulet disclosed
      def proposeUnlockAsController(ingestLockedAmulet: Boolean) = {
        val locked = lockedAmulet(owner, BigDecimal(10), 1, BigDecimal(0))
        val lock = governanceLock(
          owner,
          1,
          unlockControllers = unlockControllers,
          lockedAmuletCid = locked.contractId,
        )
        val proposal = unlockProposal(
          owner,
          1,
          Instant.EPOCH,
          NonEmptyList.one(controller),
          time(2).toInstant,
          fullSpec = fullLockSpecification(
            new splice.governancelock.governancelockkind.GLK_SuperValidatorRightsOwner("sv1"),
            unlockControllers = unlockControllers,
          ).fullLockSpecificationValue,
        )
        for {
          store <- mkStore()
          _ <- ingestTransferContext(store)
          _ <- ingestLockedAmuletIf(ingestLockedAmulet, locked)(store)
          _ <- dummyDomain.create(lock, createdEventSignatories = Seq(dsoParty, owner))(
            store.multiDomainAcsStore
          )
          _ <- dummyDomain.create(proposal)(store.multiDomainAcsStore)
          handler = mkTransferInstructionHandler(store)
          result <- handler
            .getTransferInstructionAcceptContext(
              v1.Resource.GetTransferInstructionAcceptContextResponse
            )(proposal.contractId.contractId, v1.definitions.GetChoiceContextRequest())(
              traceContext
            )
            .transform(Success(_))
        } yield (result, lock, locked)
      }

      "disclose the owner's LockedAmulet, but not the lock" in {
        proposeUnlockAsController(ingestLockedAmulet = true).map { case (result, lock, locked) =>
          inside(result) {
            case Success(v1.Resource.GetTransferInstructionAcceptContextResponseOK(context)) =>
              val disclosed = context.disclosedContracts.map(_.contractId)
              disclosed should contain(locked.contractId.contractId)
              disclosed should not contain lock.contractId.contractId
          }
        }
      }

      "fail if the owner's LockedAmulet is not found" in {
        proposeUnlockAsController(ingestLockedAmulet = false).map { case (result, lock, locked) =>
          inside(result) { case Failure(e: StatusRuntimeException) =>
            e.getStatus.getCode shouldBe Status.Code.NOT_FOUND
            e.getStatus.getDescription should include(
              s"LockedAmulet '${locked.contractId.contractId}' of GovernanceLock " +
                s"'${lock.contractId.contractId}' not found"
            )
          }
        }
      }
    }

    "GovernanceLockSubstitution reject context" should {
      val proposer = userParty(2)
      val svLockKind =
        new splice.governancelock.governancelockkind.GLK_SuperValidatorRightsOwner("sv1")

      // A substitution proposed by a party other than the target lock owner holds the
      // proposer's LockedAmulet, so rejecting it needs that LockedAmulet
      def proposeSubstitution(
          ingestLockedAmulet: Boolean,
          targetSpecification: splice.governancelock.GovernanceLockSpecification =
            fullLockSpecification(svLockKind),
      ) = {
        val locked = lockedAmulet(proposer, BigDecimal(10), 1, BigDecimal(0))
        val substitution = contract(
          identifier =
            splice.governancelock.substitution.GovernanceLockSubstitution.TEMPLATE_ID_WITH_PACKAGE_ID,
          contractId =
            new splice.governancelock.substitution.GovernanceLockSubstitution.ContractId(nextCid()),
          payload = new splice.governancelock.substitution.GovernanceLockSubstitution(
            new splice.governancelock.GovernanceLockKey(
              dsoParty.toProtoPrimitive,
              userParty(1).toProtoPrimitive,
              targetSpecification,
            ),
            proposer.toProtoPrimitive,
            BigDecimal(10).bigDecimal,
            Optional.of(locked.contractId),
            Instant.EPOCH,
            time(2).toInstant,
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
          ),
        )
        for {
          store <- mkStore()
          _ <- ingestTransferContext(store)
          _ <- ingestLockedAmuletIf(ingestLockedAmulet, locked)(store)
          _ <- dummyDomain.create(
            substitution,
            createdEventSignatories = Seq(dsoParty, proposer),
          )(store.multiDomainAcsStore)
          result <- mkTransferInstructionHandler(store)
            .getTransferInstructionRejectContext(
              v1.Resource.GetTransferInstructionRejectContextResponse
            )(substitution.contractId.contractId, v1.definitions.GetChoiceContextRequest())(
              traceContext
            )
            .transform(Success(_))
        } yield (result, substitution, locked)
      }

      "disclose the proposal's LockedAmulet" in {
        proposeSubstitution(ingestLockedAmulet = true).map { case (result, _, locked) =>
          inside(result) {
            case Success(v1.Resource.GetTransferInstructionRejectContextResponseOK(context)) =>
              context.disclosedContracts.map(_.contractId) should contain(
                locked.contractId.contractId
              )
          }
        }
      }

      "fail if the proposal's LockedAmulet is not found" in {
        proposeSubstitution(ingestLockedAmulet = false).map { case (result, substitution, locked) =>
          inside(result) { case Failure(e: StatusRuntimeException) =>
            e.getStatus.getCode shouldBe Status.Code.NOT_FOUND
            e.getStatus.getDescription should include(
              s"LockedAmulet '${locked.contractId.contractId}' not found for " +
                s"GovernanceLockSubstitution '${substitution.contractId.contractId}'"
            )
          }
        }
      }

      "not fail if the proposal's LockedAmulet is not found and the target vesting lock expired" in {
        proposeSubstitution(
          ingestLockedAmulet = false,
          targetSpecification = vestingLockSpecification(svLockKind, endTime = Instant.EPOCH),
        ).map { case (result, _, locked) =>
          inside(result) {
            case Success(v1.Resource.GetTransferInstructionRejectContextResponseOK(context)) =>
              context.disclosedContracts.map(_.contractId) should not contain
                locked.contractId.contractId
          }
        }
      }
    }

    "TransferFactory_Transfer for a governance lock" should {
      val owner = userParty(1)

      // The owner transfers its lock, so the factory lookup discloses the lock's LockedAmulet
      // on a best-effort basis
      def getTransferLockFactory(ingestLockedAmulet: Boolean) = {
        val locked = lockedAmulet(owner, BigDecimal(10), 1, BigDecimal(0))
        val lock = governanceLock(owner, 1, lockedAmuletCid = locked.contractId)
        val rules = externalPartyAmuletRules()
        val memo = GovernanceLockUtil.Memo.encodeFields(
          Map(
            GovernanceLockUtil.Memo.requestKey -> GovernanceLockUtil.Memo.transferRequest,
            GovernanceLockUtil.Memo.lockKindKey -> GovernanceLockUtil.LockKind.SuperValidator.kind,
            GovernanceLockUtil.Memo.lockSubjectKey -> "sv1",
          )
        )
        val choiceArgs = new splice.api.token.transferinstructionv1.TransferFactory_Transfer(
          dsoParty.toProtoPrimitive,
          new splice.api.token.transferinstructionv1.Transfer(
            owner.toProtoPrimitive,
            GovernanceLockUtil.lockManagerParty.toProtoPrimitive,
            BigDecimal(5).bigDecimal,
            new splice.api.token.holdingv1.InstrumentId(dsoParty.toProtoPrimitive, "Amulet"),
            Instant.EPOCH,
            time(2).toInstant,
            Collections.emptyList(),
            new splice.api.token.metadatav1.Metadata(
              Map(TokenStandardMetadata.reasonMetaKey -> memo).asJava
            ),
          ),
          new splice.api.token.metadatav1.ExtraArgs(
            new splice.api.token.metadatav1.ChoiceContext(Collections.emptyMap()),
            new splice.api.token.metadatav1.Metadata(Collections.emptyMap()),
          ),
        )
        for {
          store <- mkStore()
          _ <- ingestTransferContext(store)
          _ <- dummyDomain.create(rules)(store.multiDomainAcsStore)
          _ <- dummyDomain.create(dsoRules(dsoParty))(store.multiDomainAcsStore)
          _ <- ingestLockedAmuletIf(ingestLockedAmulet, locked)(store)
          _ <- dummyDomain.create(lock, createdEventSignatories = Seq(dsoParty, owner))(
            store.multiDomainAcsStore
          )
          handler = mkTransferInstructionHandler(store)
          result <- handler
            .getTransferFactory(v1.Resource.GetTransferFactoryResponse)(
              v1.definitions.GetFactoryRequest(
                choiceArguments = io.circe.parser
                  .parse(choiceArgs.toJson)
                  .fold(err => fail(s"Invalid choice arguments: $err"), identity)
              )
            )(traceContext)
            .transform(Success(_))
        } yield (result, rules, locked)
      }

      "disclose the lock's LockedAmulet" in {
        getTransferLockFactory(ingestLockedAmulet = true).map { case (result, rules, locked) =>
          inside(result) { case Success(v1.Resource.GetTransferFactoryResponseOK(factory)) =>
            factory.factoryId shouldBe rules.contractId.contractId
            factory.choiceContext.disclosedContracts.map(_.contractId) should contain(
              locked.contractId.contractId
            )
          }
        }
      }

      "not fail if the lock's LockedAmulet is missing" in {
        getTransferLockFactory(ingestLockedAmulet = false).map { case (result, rules, locked) =>
          inside(result) { case Success(v1.Resource.GetTransferFactoryResponseOK(factory)) =>
            factory.factoryId shouldBe rules.contractId.contractId
            factory.choiceContext.disclosedContracts.map(_.contractId) should not contain
              locked.contractId.contractId
          }
        }
      }
    }

    "lookupTransferPreapprovalByParty" should {
      "return the TransferPreapproval contract signed by the specified party if available" in {
        val wanted = transferPreapproval(userParty(1), providerParty(1), time(0), time(1))
        val unwanted = transferPreapproval(userParty(2), providerParty(1), time(0), time(1))
        val expectedResult = Some(ContractWithState(wanted, Assigned(dummyDomain)))
        for {
          store <- mkStore()
          _ <- dummyDomain.create(wanted)(store.multiDomainAcsStore)
          _ <- dummyDomain.create(unwanted)(store.multiDomainAcsStore)
        } yield {
          store.lookupTransferPreapprovalByParty(userParty(1)).futureValue should be(expectedResult)
          store.lookupTransferPreapprovalByParty(userParty(3)).futureValue should be(None)
        }
      }

      "return the latest created TransferPreapproval contract if there are multiple" in {
        val older =
          transferPreapproval(userParty(1), providerParty(1), validFrom = time(0), time(1))
        val newer =
          transferPreapproval(userParty(1), providerParty(2), validFrom = time(2), time(3))
        val expectedResult = Some(ContractWithState(newer, Assigned(dummyDomain)))
        for {
          store <- mkStore()
          _ <- dummyDomain.create(older)(store.multiDomainAcsStore)
          _ <- dummyDomain.create(newer)(store.multiDomainAcsStore)
        } yield {
          store.lookupTransferPreapprovalByParty(userParty(1)).futureValue should be(expectedResult)
        }
      }
    }

    "lookupDedicatedSynchronizer" should {
      val synchronizerA = "dedicated-synchronizer::1220aaaa"
      val synchronizerB = "dedicated-synchronizer::1220bbbb"
      def lookup(store: ScanStore, synchronizerId: String) =
        store.lookupDedicatedSynchronizer(SynchronizerId.tryFromString(synchronizerId))

      "return the registration of the synchronizer if it is registered" in {
        val wanted = registeredSynchronizer(synchronizerA)
        val unwanted = registeredSynchronizer(synchronizerB)
        for {
          store <- mkStore()
          _ <- dummyDomain.create(wanted)(store.multiDomainAcsStore)
          _ <- dummyDomain.create(unwanted)(store.multiDomainAcsStore)
        } yield {
          lookup(store, synchronizerA).futureValue shouldBe Some(
            ContractWithState(wanted, Assigned(dummyDomain))
          )
          lookup(store, "dedicated-synchronizer::1220cccc").futureValue shouldBe None
        }
      }

      "return the most recently created registration if a synchronizer has several" in {
        def newerAndOlder(synchronizerId: String) = (
          registeredSynchronizer(synchronizerId).copy(createdAt = Instant.EPOCH.plusSeconds(60)),
          registeredSynchronizer(synchronizerId, paymaster = providerParty(2))
            .copy(createdAt = Instant.EPOCH),
        )
        // ingested in both orders, as the pick must not depend on it: it differs between Scans
        val (newerA, olderA) = newerAndOlder(synchronizerA)
        val (newerB, olderB) = newerAndOlder(synchronizerB)
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(Seq(newerA, olderA, olderB, newerB))(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
        } yield {
          lookup(store, synchronizerA).futureValue shouldBe Some(
            ContractWithState(newerA, Assigned(dummyDomain))
          )
          lookup(store, synchronizerB).futureValue shouldBe Some(
            ContractWithState(newerB, Assigned(dummyDomain))
          )
        }
      }

      "return the registration with the highest contract id if several were created at once" in {
        val first = registeredSynchronizer(synchronizerA)
        val second = registeredSynchronizer(synchronizerA)
        val highest = Seq(first, second).maxBy(_.contractId.contractId)
        for {
          store <- mkStore()
          _ <- dummyDomain.create(first)(store.multiDomainAcsStore)
          _ <- dummyDomain.create(second)(store.multiDomainAcsStore)
        } yield lookup(store, synchronizerA).futureValue shouldBe Some(
          ContractWithState(highest, Assigned(dummyDomain))
        )
      }

      "not return an archived registration" in {
        val archived = registeredSynchronizer(synchronizerA)
        for {
          store <- mkStore()
          _ <- dummyDomain.create(archived)(store.multiDomainAcsStore)
          _ <- dummyDomain.archive(archived)(store.multiDomainAcsStore)
        } yield lookup(store, synchronizerA).futureValue shouldBe None
      }

      "not return a registration of another DSO" in {
        val ofOtherDso = registeredSynchronizer(synchronizerA, dso = mkPartyId("other-dso"))
        for {
          store <- mkStore()
          _ <- dummyDomain.create(ofOtherDso)(store.multiDomainAcsStore)
        } yield lookup(store, synchronizerA).futureValue shouldBe None
      }

      "ingest past a registration with an invalid synchronizer id" in {
        val invalid = registeredSynchronizer("not-a-synchronizer-id")
        val valid = registeredSynchronizer(synchronizerA)
        for {
          store <- mkStore()
          // ingesting the invalid registration must not fail, so the valid one is ingested after it
          _ <- dummyDomain.create(invalid)(store.multiDomainAcsStore)
          _ <- dummyDomain.create(valid)(store.multiDomainAcsStore)
        } yield lookup(store, synchronizerA).futureValue shouldBe Some(
          ContractWithState(valid, Assigned(dummyDomain))
        )
      }
    }

    val now = Instant.now().truncatedTo(ChronoUnit.MICROS)
    val timeInThePast = now.minusSeconds(3600)

    "listEntries" should {
      "list entries with prefix" in {
        for {
          store <- mkStore()
          unwantedContract = ansEntry(1, "unwanted")
          wantedContract = ansEntry(2, "wanted")
          wantedContract2 = ansEntry(3, "wanted2")
          expiredContract = ansEntry(4, "wanted3", timeInThePast)
          _ <- dummyDomain.create(unwantedContract)(store.multiDomainAcsStore)
          _ <- dummyDomain.create(wantedContract)(store.multiDomainAcsStore)
          _ <- dummyDomain.create(wantedContract2)(store.multiDomainAcsStore)
          _ <- dummyDomain.create(expiredContract)(store.multiDomainAcsStore)
          expectedResult = Seq(
            ContractWithState(wantedContract, Assigned(dummyDomain)),
            ContractWithState(wantedContract2, Assigned(dummyDomain)),
          )
        } yield {
          store
            .listEntries("wanted", CantonTimestamp.assertFromInstant(now))
            .futureValue should be(
            expectedResult
          )
          store.listEntries("dummy", CantonTimestamp.assertFromInstant(now)).futureValue should be(
            Seq.empty
          )
        }
      }
    }

    "lookupEntryByName" should {
      "return None for no entry" in {
        for {
          store <- mkStore()
          result <- store.lookupEntryByName("nope", CantonTimestamp.assertFromInstant(now))
        } yield result should be(None)
      }

      "return the entry with the exact name" in {
        for {
          store <- mkStore()
          unwantedContract = ansEntry(1, "unwanted")
          expiredContract = ansEntry(2, "wanted", timeInThePast)
          wantedContract = ansEntry(3, "wanted")
          _ <- dummyDomain.create(unwantedContract)(store.multiDomainAcsStore)
          _ <- dummyDomain.create(expiredContract)(store.multiDomainAcsStore)
          _ <- dummyDomain.create(wantedContract)(store.multiDomainAcsStore)
        } yield {
          store
            .lookupEntryByName(
              "wanted",
              CantonTimestamp.assertFromInstant(timeInThePast.minusSeconds(10)),
            )
            .futureValue should be(
            Some(ContractWithState(expiredContract, Assigned(dummyDomain)))
          )
          store
            .lookupEntryByName("wanted", CantonTimestamp.assertFromInstant(now))
            .futureValue should be(
            Some(ContractWithState(wantedContract, Assigned(dummyDomain)))
          )
        }
      }
    }

    "lookupEntryByParty" should {
      "return the first lexicographical entry of the user" in {
        for {
          store <- mkStore()
          unwantedContract = ansEntry(1, "unwanted")
          expiredContract = ansEntry(2, "expired", timeInThePast)
          bContract = ansEntry(2, "b")
          aContract = ansEntry(2, "a")
          _ <- dummyDomain.create(unwantedContract)(store.multiDomainAcsStore)
          _ <- dummyDomain.create(expiredContract)(store.multiDomainAcsStore)
          _ <- dummyDomain.create(bContract)(store.multiDomainAcsStore)
          _ <- dummyDomain.create(aContract)(store.multiDomainAcsStore)
        } yield {
          store
            .lookupEntryByParty(
              userParty(2),
              CantonTimestamp.assertFromInstant(timeInThePast.minusSeconds(10)),
            )
            .futureValue should be(Some(ContractWithState(aContract, Assigned(dummyDomain))))
          store
            .lookupEntryByParty(userParty(2), CantonTimestamp.assertFromInstant(now))
            .futureValue should be(Some(ContractWithState(aContract, Assigned(dummyDomain))))
        }
      }
    }

    "votes" should {

      "listVoteRequestResults" should {

        "list all past VoteRequestResult" in {
          val store = mkStore().futureValue
          val voteRequestContracts = mkVoteRequests()
          assertListOfAllPastVoteRequestResults(voteRequestContracts, store)
        }

        "return results in effective-at order, independent of ingestion and record time" in {
          val baseTime = Instant.now().truncatedTo(ChronoUnit.MICROS)
          def recordTime(n: Int) = baseTime.plusSeconds(n.toLong)
          def effectiveAt(n: Int) = baseTime.plus((5 - n).toLong, ChronoUnit.DAYS)
          val voteRequests = (1 to 4).map { n =>
            voteRequest(
              requester = userParty(n),
              votes = Seq(
                new Vote(userParty(n).toProtoPrimitive, true, new Reason("", ""), Optional.empty())
              ),
            )
          }
          val results =
            (1 to 4).map(n =>
              mkVoteRequestResult(voteRequests(n - 1), effectiveAt = effectiveAt(n))
            )
          def closeVoteRequest(store: ScanStore, n: Int) =
            dummyDomain.exercise(
              contract = dsoRules(dsoParty),
              interfaceId = Some(DsoRules.TEMPLATE_ID_WITH_PACKAGE_ID),
              choiceName = DsoRulesCloseVoteRequest.choice.name,
              choiceArgument = mkCloseVoteRequest(voteRequests(n - 1).contractId),
              exerciseResult = results(n - 1).toValue,
              recordTime = recordTime(n),
            )(store.multiDomainAcsStore)
          for {
            store <- mkStore()
            _ <- MonadUtil.sequentialTraverse(voteRequests)(
              dummyDomain.create(_)(store.multiDomainAcsStore)
            )
            _ <- closeVoteRequest(store, 3)
            _ <- closeVoteRequest(store, 4)
            _ <- closeVoteRequest(store, 2)
            _ <- closeVoteRequest(store, 1)
            page1 <- store.listVoteRequestResults(
              VoteResultsFilters(),
              PageLimit.tryCreate(3),
            )
            page2 <- store.listVoteRequestResults(
              VoteResultsFilters(),
              PageLimit.tryCreate(3),
              page1.nextPageToken,
            )
          } yield {
            page1.resultsInPage.map(_.request.requester) shouldBe
              Seq(1, 2, 3).map(userParty(_).toProtoPrimitive)
            page2.resultsInPage.map(_.request.requester) shouldBe
              Seq(4).map(userParty(_).toProtoPrimitive)
          }
        }

        "order by coalesce(effectiveAt, completedAt) across mixed precision, tie-broken by entry_number" in {
          val base = Instant.parse("2024-03-01T10:00:00Z")
          val accepted = Set(1, 3, 4, 6)
          val sortKeyAt = Map(
            1 -> base.plusSeconds(1),
            2 -> base.plusSeconds(2).plusMillis(500),
            3 -> base.plusSeconds(10),
            4 -> base.plusSeconds(10),
            5 -> base.plusSeconds(20).plusNanos(123000),
            6 -> base.plusSeconds(45).plusMillis(900),
          )
          def recordTime(n: Int) = base.plusSeconds(100L + n.toLong)
          val voteRequests = (1 to 6).map { n =>
            voteRequest(
              requester = userParty(n),
              votes = Seq(
                new Vote(userParty(n).toProtoPrimitive, true, new Reason("", ""), Optional.empty())
              ),
            )
          }
          val results =
            (1 to 6).map(n =>
              if (accepted(n)) mkVoteRequestResult(voteRequests(n - 1), effectiveAt = sortKeyAt(n))
              else mkRejectedVoteRequestResult(voteRequests(n - 1), completedAt = sortKeyAt(n))
            )
          def closeVoteRequest(store: ScanStore, n: Int) =
            dummyDomain.exercise(
              contract = dsoRules(dsoParty),
              interfaceId = Some(DsoRules.TEMPLATE_ID_WITH_PACKAGE_ID),
              choiceName = DsoRulesCloseVoteRequest.choice.name,
              choiceArgument = mkCloseVoteRequest(voteRequests(n - 1).contractId),
              exerciseResult = results(n - 1).toValue,
              recordTime = recordTime(n),
            )(store.multiDomainAcsStore)
          for {
            store <- mkStore()
            _ <- MonadUtil.sequentialTraverse(voteRequests)(
              dummyDomain.create(_)(store.multiDomainAcsStore)
            )
            _ <- closeVoteRequest(store, 3)
            _ <- closeVoteRequest(store, 1)
            _ <- closeVoteRequest(store, 5)
            _ <- closeVoteRequest(store, 4)
            _ <- closeVoteRequest(store, 2)
            _ <- closeVoteRequest(store, 6)
            page1 <- store.listVoteRequestResults(
              VoteResultsFilters(),
              PageLimit.tryCreate(3),
            )
            page2 <- store.listVoteRequestResults(
              VoteResultsFilters(),
              PageLimit.tryCreate(3),
              page1.nextPageToken,
            )
          } yield {
            page1.resultsInPage.map(_.request.requester) shouldBe
              Seq(6, 5, 4).map(userParty(_).toProtoPrimitive)
            page2.resultsInPage.map(_.request.requester) shouldBe
              Seq(3, 2, 1).map(userParty(_).toProtoPrimitive)
          }
        }
      }

      "countVoteRequestResults" should {

        "count vote results matching the filters" in {
          val base = Instant.parse("2024-03-01T10:00:00Z")
          val accepted = Set(1, 3, 4, 6)
          def sortKeyAt(n: Int) = base.plusSeconds(n.toLong)
          def recordTime(n: Int) = base.plusSeconds(100L + n.toLong)
          val voteRequests = (1 to 6).map { n =>
            voteRequest(
              requester = userParty(n),
              votes = Seq(
                new Vote(userParty(n).toProtoPrimitive, true, new Reason("", ""), Optional.empty())
              ),
            )
          }
          val results =
            (1 to 6).map(n =>
              if (accepted(n)) mkVoteRequestResult(voteRequests(n - 1), effectiveAt = sortKeyAt(n))
              else mkRejectedVoteRequestResult(voteRequests(n - 1), completedAt = sortKeyAt(n))
            )
          def closeVoteRequest(store: ScanStore, n: Int) =
            dummyDomain.exercise(
              contract = dsoRules(dsoParty),
              interfaceId = Some(DsoRules.TEMPLATE_ID_WITH_PACKAGE_ID),
              choiceName = DsoRulesCloseVoteRequest.choice.name,
              choiceArgument = mkCloseVoteRequest(voteRequests(n - 1).contractId),
              exerciseResult = results(n - 1).toValue,
              recordTime = recordTime(n),
            )(store.multiDomainAcsStore)
          for {
            store <- mkStore()
            _ <- MonadUtil.sequentialTraverse(voteRequests)(
              dummyDomain.create(_)(store.multiDomainAcsStore)
            )
            _ <- MonadUtil.sequentialTraverse(1 to 6)(closeVoteRequest(store, _))
            total <- store.countVoteRequestResults(VoteResultsFilters())
            acceptedCount <- store.countVoteRequestResults(
              VoteResultsFilters(accepted = Some(true))
            )
            rejectedCount <- store.countVoteRequestResults(
              VoteResultsFilters(accepted = Some(false))
            )
            requesterCount <- store.countVoteRequestResults(
              VoteResultsFilters(requester = Some(userParty(1).toProtoPrimitive))
            )
          } yield {
            total shouldBe 6L
            acceptedCount shouldBe 4L
            rejectedCount shouldBe 2L
            requesterCount shouldBe 1L
          }
        }
      }

      "lookupLatestSvRewardWeightChange" should {

        "return the weight of the latest accepted UpdateSvRewardWeight before the given time" in {
          val sv = userParty(42)
          val firstVoteAt = Instant.now().truncatedTo(ChronoUnit.MICROS)
          val secondVoteAt = firstVoteAt.plusSeconds(10)
          def updateWeightAction(weight: Long) = new ARC_DsoRules(
            new SRARC_UpdateSvRewardWeight(
              new DsoRules_UpdateSvRewardWeight(sv.toProtoPrimitive, weight)
            )
          )
          val firstVote =
            voteRequest(
              requester = userParty(1),
              votes = Seq.empty,
              action = updateWeightAction(30000L),
            )
          val secondVote =
            voteRequest(
              requester = userParty(1),
              votes = Seq.empty,
              action = updateWeightAction(50000L),
            )
          for {
            store <- mkStore()
            noVotes <- store.lookupLatestSvRewardWeightChange(sv, None)
            _ <- dummyDomain.create(firstVote)(store.multiDomainAcsStore)
            _ <- dummyDomain.exercise(
              contract = dsoRules(dsoParty),
              interfaceId = Some(DsoRules.TEMPLATE_ID_WITH_PACKAGE_ID),
              choiceName = DsoRulesCloseVoteRequest.choice.name,
              mkCloseVoteRequest(firstVote.contractId),
              mkVoteRequestResult(firstVote, effectiveAt = firstVoteAt).toValue,
              txEffectiveAt = firstVoteAt,
              recordTime = firstVoteAt,
            )(store.multiDomainAcsStore)
            _ <- dummyDomain.create(secondVote)(store.multiDomainAcsStore)
            _ <- dummyDomain.exercise(
              contract = dsoRules(dsoParty),
              interfaceId = Some(DsoRules.TEMPLATE_ID_WITH_PACKAGE_ID),
              choiceName = DsoRulesCloseVoteRequest.choice.name,
              mkCloseVoteRequest(secondVote.contractId),
              mkVoteRequestResult(secondVote, effectiveAt = secondVoteAt).toValue,
              txEffectiveAt = secondVoteAt,
              recordTime = secondVoteAt,
            )(store.multiDomainAcsStore)
            latest <- store.lookupLatestSvRewardWeightChange(sv, None)
            beforeSecondVote <- store.lookupLatestSvRewardWeightChange(
              sv,
              Some(secondVoteAt.toString),
            )
            unknown <- store.lookupLatestSvRewardWeightChange(userParty(999), None)
          } yield {
            noVotes shouldBe None
            latest shouldBe Some(50000L)
            beforeSecondVote shouldBe Some(30000L)
            unknown shouldBe None
          }
        }
      }

      "listVoteRequestsByTrackingCid" should {

        "return all votes by their VoteRequest contract ids" in {
          val goodVotes = (1 to 3).map(n =>
            Seq(n, n + 3)
              .map(i =>
                new Vote(userParty(i).toProtoPrimitive, true, new Reason("", ""), Optional.empty())
              )
          )
          val badVotes = (1 to 3).map(n =>
            Seq(n)
              .map(i =>
                new Vote(userParty(i).toProtoPrimitive, true, new Reason("", ""), Optional.empty())
              )
          )
          val goodVoteRequests =
            (1 to 3).map(n =>
              voteRequest(
                requester = userParty(n),
                votes = goodVotes(n - 1),
              )
            )
          val badVoteRequests =
            (4 to 6).map(n => voteRequest(requester = userParty(n), votes = badVotes(n - 4)))
          for {
            store <- mkStore()
            _ <- MonadUtil.sequentialTraverse(goodVoteRequests ++ badVoteRequests)(
              dummyDomain.create(_)(store.multiDomainAcsStore)
            )
            result <- store.listVoteRequestsByTrackingCid(goodVoteRequests.map(_.contractId))
            votes = result.flatMap(_.payload.votes.values().asScala)
          } yield {
            votes should contain theSameElementsAs (goodVotes.flatten)
          }
        }
      }
    }
  }
  def mkVoteRequests(): Vector[Contract[VoteRequest.ContractId, VoteRequest]] = {
    val voteRequestContract1 = voteRequest(
      requester = userParty(1),
      votes = (1 to 4)
        .map(n =>
          new Vote(
            userParty(n).toProtoPrimitive,
            true,
            new Reason("", ""),
            Optional.empty(),
          )
        ),
    )
    val voteRequestContract2 = voteRequest(
      requester = userParty(2),
      votes = (1 to 4)
        .map(n =>
          new Vote(
            userParty(n).toProtoPrimitive,
            true,
            new Reason("", ""),
            Optional.empty(),
          )
        ),
    )
    Vector(voteRequestContract1, voteRequestContract2)
  }
  def assertListOfAllPastVoteRequestResults(
      voteRequestContracts: Vector[Contract[VoteRequest.ContractId, VoteRequest]],
      store: ScanStore,
  ) = {
    val voteRequestContract1 = voteRequestContracts(0)
    val voteRequestContract2 = voteRequestContracts(1)

    for {
      _ <- dummyDomain.create(voteRequestContract1)(store.multiDomainAcsStore)
      result1 = mkVoteRequestResult(
        voteRequestContract1
      )
      _ <- dummyDomain.exercise(
        contract = dsoRules(dsoParty),
        interfaceId = Some(DsoRules.TEMPLATE_ID_WITH_PACKAGE_ID),
        choiceName = DsoRulesCloseVoteRequest.choice.name,
        mkCloseVoteRequest(
          voteRequestContract1.contractId
        ),
        result1.toValue,
      )(
        store.multiDomainAcsStore
      )
      _ <- dummyDomain.create(voteRequestContract2)(store.multiDomainAcsStore)
      result2 = mkVoteRequestResult(
        voteRequestContract2,
        effectiveAt = Instant.now().plusSeconds(1).truncatedTo(ChronoUnit.MICROS),
      )
      _ <- dummyDomain.exercise(
        contract = dsoRules(dsoParty),
        interfaceId = Some(DsoRules.TEMPLATE_ID_WITH_PACKAGE_ID),
        choiceName = DsoRulesCloseVoteRequest.choice.name,
        mkCloseVoteRequest(
          voteRequestContract2.contractId
        ),
        result2.toValue,
      )(
        store.multiDomainAcsStore
      )
    } yield {
      store
        .listVoteRequestResults(
          VoteResultsFilters(actionName = Some("AddSv"), accepted = Some(true)),
          PageLimit.tryCreate(1),
        )
        .futureValue
        .resultsInPage
        .toList
        .loneElement shouldBe result2
      store
        .listVoteRequestResults(
          VoteResultsFilters(actionName = Some("SRARC_AddSv"), accepted = Some(false)),
          PageLimit.tryCreate(1),
        )
        .futureValue
        .resultsInPage
        .toList
        .size shouldBe (0)
      store
        .listVoteRequestResults(
          VoteResultsFilters(),
          PageLimit.tryCreate(1),
        )
        .futureValue
        .resultsInPage
        .toList
        .size shouldBe (1)
      store
        .listVoteRequestResults(
          VoteResultsFilters(effectiveFrom =
            Some(Instant.now().truncatedTo(ChronoUnit.MICROS).plusSeconds(3600).toString)
          ),
          PageLimit.tryCreate(1),
        )
        .futureValue
        .resultsInPage
        .toList
        .size shouldBe (0)
      store
        .listVoteRequestResults(
          VoteResultsFilters(effectiveFrom =
            Some(Instant.now().truncatedTo(ChronoUnit.MICROS).minusSeconds(3600).toString)
          ),
          PageLimit.tryCreate(1),
        )
        .futureValue
        .resultsInPage
        .toList
        .size shouldBe (1)
    }
  }

  protected def mkStore(
      dsoParty: PartyId = dsoParty,
      acsStoreDescriptorUserVersion: Option[Long] = None,
      txLogStoreDescriptorUserVersion: Option[Long] = None,
  ): Future[ScanStore]

  protected def mkUpdateHistory(
      migrationId: Long,
      timeStart: CantonTimestamp,
      partitionRunwayDays: Int = 7,
  ): Future[UpdateHistory]

  private lazy val user1 = userParty(1)
}
trait AmuletTransferUtil { self: StoreTestBase =>
  def mkInputAmulet() = {
    new splice.amuletrules.transferinput.InputAmulet(
      new splice.amulet.Amulet.ContractId(nextCid())
    )
  }

  def mkTransferOutput(
      receiver: PartyId,
      amount: BigDecimal,
      receiverFeeRatio: BigDecimal = BigDecimal(0.0),
  ): splice.amuletrules.TransferOutput =
    new splice.amuletrules.TransferOutput(
      receiver.toProtoPrimitive,
      receiverFeeRatio.bigDecimal,
      amount.bigDecimal,
      Optional.empty(),
      Optional.empty(),
    )

  def mkTransfer(receiver: PartyId, amount: Double) =
    new splice.amuletrules.Transfer(
      receiver.toProtoPrimitive,
      receiver.toProtoPrimitive,
      java.util.List.of(mkInputAmulet()),
      java.util.List.of(mkTransferOutput(receiver, amount)),
      Optional.empty(),
    )

  def mkTransferContext() = new splice.amuletrules.TransferContext(
    new roundCodegen.OpenMiningRound.ContractId(nextCid()),
    java.util.Map.of(),
    java.util.Map.of(),
    Optional.empty(),
  )

  def mkPaymentTransferContext(amuletRules: splice.amuletrules.AmuletRules.ContractId) =
    new splice.amuletrules.PaymentTransferContext(
      amuletRules,
      mkTransferContext(),
    )

  def mkTransferInputOutput(
      sender: PartyId,
      provider: PartyId,
      transferInputs: List[splice.amuletrules.TransferInput],
      transferOutputs: List[splice.amuletrules.TransferOutput],
  ): splice.amuletrules.Transfer =
    new splice.amuletrules.Transfer(
      sender.toProtoPrimitive,
      provider.toProtoPrimitive,
      transferInputs.asJava,
      transferOutputs.asJava,
      Optional.empty(),
    )

  def mkAmuletRules_Transfer(transfer: splice.amuletrules.Transfer) =
    new splice.amuletrules.AmuletRules_Transfer(
      transfer,
      mkTransferContext(),
      Optional.of(dsoParty.toProtoPrimitive),
    ).toValue

  def mkAmuletRulesTransfer(receiver: PartyId, amount: Double) =
    new splice.amuletrules.AmuletRules_Transfer(
      mkTransfer(receiver, amount),
      mkTransferContext(),
      Optional.of(dsoParty.toProtoPrimitive),
    ).toValue

  def mkTransferSummary(
      inputAppRewardAmount: Double,
      inputValidatorRewardAmount: Double,
      inputSvRewardAmount: Double,
      inputAmuletAmount: Double,
      balanceChanges: Map[String, splice.amuletrules.BalanceChange],
      amuletPrice: Double,
  ) = new splice.amuletrules.TransferSummary(
    damlDecimal(inputAppRewardAmount),
    damlDecimal(inputValidatorRewardAmount),
    damlDecimal(inputSvRewardAmount),
    damlDecimal(inputAmuletAmount),
    balanceChanges.asJava,
    damlDecimal(0.0),
    java.util.List.of(damlDecimal(0.0)),
    damlDecimal(0.0),
    damlDecimal(0.0),
    damlDecimal(amuletPrice),
    // the validator faucet amount is already included in the `inputValidatorRewardAmount`,
    // We'll set this here once we add support for showing faucet coupon rewards separately
    // from the usage-based validator rewards.
    // TODO(#968): track faucet coupon inputs separately
    java.util.Optional.empty(),
    java.util.Optional.empty(),
    java.util.Optional.empty(),
  )

  def mkTransferResult(
      round: Long,
      inputAppRewardAmount: Double,
      inputValidatorRewardAmount: Double,
      inputSvRewardAmount: Double,
      inputAmuletAmount: Double,
      balanceChanges: Map[String, splice.amuletrules.BalanceChange],
      amuletPrice: Double,
  ) =
    new splice.amuletrules.TransferResult(
      new splice.types.Round(round),
      mkTransferSummary(
        inputAppRewardAmount,
        inputValidatorRewardAmount,
        inputSvRewardAmount,
        inputAmuletAmount,
        balanceChanges,
        amuletPrice,
      ),
      java.util.List.of(),
      Optional.empty(),
      Optional.empty(),
    )

  def mkTransferResultRecord(
      round: Long,
      inputAppRewardAmount: Double,
      inputValidatorRewardAmount: Double,
      inputSvRewardAmount: Double,
      inputAmuletAmount: Double,
      balanceChanges: Map[String, splice.amuletrules.BalanceChange],
      amuletPrice: Double,
  ) = mkTransferResult(
    round,
    inputAppRewardAmount,
    inputValidatorRewardAmount,
    inputSvRewardAmount,
    inputAmuletAmount,
    balanceChanges,
    amuletPrice,
  ).toValue

  def mkAmuletRules_BuyMemberTrafficResult(
      round: Long,
      inputAppRewardAmount: Double,
      inputValidatorRewardAmount: Double,
      inputAmuletAmount: Double,
      balanceChanges: Map[String, splice.amuletrules.BalanceChange],
      amuletPrice: Double,
      memberTrafficCid: MemberTraffic.ContractId,
  ) =
    new AmuletRules_BuyMemberTrafficResult(
      new Round(round),
      mkTransferSummary(
        inputAppRewardAmount,
        inputValidatorRewardAmount,
        0.0,
        inputAmuletAmount,
        balanceChanges,
        amuletPrice,
      ),
      new java.math.BigDecimal(inputAmuletAmount),
      memberTrafficCid,
      Optional.empty(),
      Optional.empty(),
    ).toValue

  def amuletRulesBuyMemberTrafficTransaction(
      provider: PartyId,
      memberId: Member,
      round: Long,
      extraTraffic: Long,
      ccSpent: Double,
  )(offset: Long) = {
    // This is a non-consuming choice, the store should not mind that some of the referenced contracts don't exist
    val amuletRulesCid = nextCid()

    val memberTrafficCid = new MemberTraffic.ContractId(validContractId(round.toInt))

    val createdAmulet = amulet(provider, ccSpent, round, holdingFee)
    val amuletCreateEvent = toCreatedEvent(createdAmulet, signatories = Seq(provider, dsoParty))
    val amuletArchiveEvent = exercisedEvent(
      createdAmulet.contractId.contractId,
      amuletCodegen.Amulet.TEMPLATE_ID_WITH_PACKAGE_ID,
      Some(splice.amulet.Amulet.TEMPLATE_ID_WITH_PACKAGE_ID),
      amuletCodegen.Amulet.CHOICE_Archive.name,
      consuming = true,
      new DamlRecord(),
      damlUnit.getInstance(),
    )

    mkExerciseTx(
      offset,
      exercisedEvent(
        amuletRulesCid,
        splice.amuletrules.AmuletRules.TEMPLATE_ID_WITH_PACKAGE_ID,
        None,
        splice.amuletrules.AmuletRules.CHOICE_AmuletRules_BuyMemberTraffic.name,
        consuming = false,
        new splice.amuletrules.AmuletRules_BuyMemberTraffic(
          java.util.List.of(),
          mkTransferContext(),
          provider.toProtoPrimitive,
          memberId.toProtoPrimitive,
          dummyDomain.toProtoPrimitive,
          domainMigrationId,
          extraTraffic,
          Optional.of(dsoParty.toProtoPrimitive),
          Optional.empty(),
        ).toValue,
        mkAmuletRules_BuyMemberTrafficResult(
          round = round,
          inputAppRewardAmount = 0,
          inputValidatorRewardAmount = 0,
          inputAmuletAmount = ccSpent,
          balanceChanges = Map.empty,
          amuletPrice = 0.0005,
          memberTrafficCid = memberTrafficCid,
        ),
      ),
      Seq(
        // we don't care what the first event is for the store's purposes
        // also, the creation of the burnt amulet should occur somewhere in the tx tree
        amuletCreateEvent,
        amuletArchiveEvent, // the third event has to be a amulet burn
      ),
      dummyDomain,
    )
  }

  /** A AmuletRules_Mint exercise event with one child Amulet create event */
  def mintTransaction(
      receiver: PartyId,
      amount: BigDecimal,
      round: Long,
      ratePerRound: BigDecimal,
      amuletPrice: Double = 1.0,
  )(
      offset: Long
  ) = {
    val amuletContract = amulet(receiver, amount, round, ratePerRound)

    // This is a non-consuming choice, the store should not mind that some of the referenced contracts don't exist
    val amuletRulesCid = nextCid()
    val openMiningRoundCid = nextCid()

    mkExerciseTx(
      offset,
      exercisedEvent(
        amuletRulesCid,
        splice.amuletrules.AmuletRules.TEMPLATE_ID_WITH_PACKAGE_ID,
        None,
        splice.amuletrules.AmuletRules.CHOICE_AmuletRules_Mint.name,
        consuming = false,
        new splice.amuletrules.AmuletRules_Mint(
          receiver.toProtoPrimitive,
          amuletContract.payload.amount.initialAmount,
          new roundCodegen.OpenMiningRound.ContractId(openMiningRoundCid),
          Optional.empty(),
        ).toValue,
        new AmuletRules_MintResult(
          new splice.amulet.AmuletCreateSummary[amuletCodegen.Amulet.ContractId](
            amuletContract.contractId,
            new java.math.BigDecimal(amuletPrice),
            new Round(round),
          )
        ).toValue,
      ),
      Seq(toCreatedEvent(amuletContract, signatories = Seq(receiver, dsoParty))),
      dummyDomain,
    )
  }

  def mkAmuletExpire() =
    new amuletCodegen.Amulet_Expire(
      new roundCodegen.OpenMiningRound.ContractId(nextCid())
    ).toValue

  def mkLockedAmuletExpireAmulet() =
    new amuletCodegen.LockedAmulet_ExpireAmulet(
      new roundCodegen.OpenMiningRound.ContractId(nextCid())
    ).toValue

  def mkAmuletExpireResult(
      owner: PartyId,
      round: Long,
      changeToInitialAmountAsOfRoundZero: BigDecimal,
      changeToHoldingFeesRate: BigDecimal,
  ) =
    new Amulet_ExpireResult(
      new splice.amulet.AmuletExpireSummary(
        owner.toProtoPrimitive,
        new splice.types.Round(round),
        changeToInitialAmountAsOfRoundZero.bigDecimal,
        changeToHoldingFeesRate.bigDecimal,
      ),
      Optional.empty(),
    ).toValue

  def amuletTemplate(amount: Double, owner: PartyId) = {
    new Amulet(
      dsoParty.toProtoPrimitive,
      owner.toProtoPrimitive,
      expiringAmount(amount),
    )
  }

  def expiringAmount(amount: Double) = new splice.fees.ExpiringAmount(
    numeric(amount),
    new splice.types.Round(0L),
    new splice.fees.RatePerRound(numeric(amount)),
  )

  def dsoRules(
      party: PartyId,
      svs: java.util.Map[String, dsorulesCodegen.SvInfo] = Collections.emptyMap(),
      epoch: Long = 123,
  ) = {
    val templateId = dsorulesCodegen.DsoRules.TEMPLATE_ID_WITH_PACKAGE_ID
    val newSynchronizerId = "new-domain-id"
    val template = new dsorulesCodegen.DsoRules(
      dsoParty.toProtoPrimitive,
      epoch,
      svs,
      Collections.emptyMap(),
      party.toProtoPrimitive,
      new dsorulesCodegen.DsoRulesConfig(
        1,
        1,
        new RelTime(1),
        new RelTime(1),
        new RelTime(1),
        new RelTime(1),
        new RelTime(1),
        new decentralizedsynchronizerCodegen.SynchronizerNodeConfigLimits(
          new cometbftCodegen.CometBftConfigLimits(1, 1, 1, 1, 1)
        ),
        1,
        new decentralizedsynchronizerCodegen.DsoDecentralizedSynchronizerConfig(
          Collections.emptyMap(),
          newSynchronizerId,
          newSynchronizerId,
        ),
        Optional.empty(),
        Optional.empty(), // voteCooldownTime
        Optional.empty(), // nextScheduledLogicalSynchronizerUpgrade
        Optional.empty(), // svOperationsSwitchOverTimes
        Optional.empty(), // governanceLockManagementConfig
      ),
      Collections.emptyMap(),
      true,
    )
    contract(
      identifier = templateId,
      contractId = new dsorulesCodegen.DsoRules.ContractId(nextCid()),
      payload = template,
    )
  }

  def ansEntry(
      n: Int,
      name: String,
      expiresAt: Instant = Instant.now().truncatedTo(ChronoUnit.MICROS).plusSeconds(3600),
  ) = {
    val template = new AnsEntry(
      userParty(n).toProtoPrimitive,
      dsoParty.toProtoPrimitive,
      name,
      s"https://example.com/$name",
      s"Test with $name",
      expiresAt,
    )

    contract(
      AnsEntry.TEMPLATE_ID_WITH_PACKAGE_ID,
      new AnsEntry.ContractId(nextCid()),
      template,
    )
  }

  def registeredSynchronizer(
      synchronizerId: String,
      paymaster: PartyId = providerParty(1),
      dso: PartyId = dsoParty,
  ) =
    contract(
      DedicatedSynchronizer.TEMPLATE_ID_WITH_PACKAGE_ID,
      new DedicatedSynchronizer.ContractId(nextCid()),
      new DedicatedSynchronizer(
        dso.toProtoPrimitive,
        synchronizerId,
        new DedicatedSynchronizerConfig(
          paymaster.toProtoPrimitive,
          numeric(1.0),
          numeric(0.5),
        ),
      ),
    )

  def memberTraffic(
      member: Member,
      domainMigrationId: Long,
      totalPurchased: Long,
      synchronizerId: String = dummyDomain.toProtoPrimitive,
  ) = {
    val template = new MemberTraffic(
      dsoParty.toProtoPrimitive,
      member.toProtoPrimitive,
      synchronizerId,
      domainMigrationId,
      totalPurchased,
      1,
      numeric(1.0),
      numeric(1.0),
    )

    contract(
      MemberTraffic.TEMPLATE_ID_WITH_PACKAGE_ID,
      new MemberTraffic.ContractId(nextCid()),
      template,
    )
  }

  lazy val domain = dummyDomain.toProtoPrimitive
}

class DbScanStoreTest
    extends ScanStoreTest
    with HasActorSystem
    with SplicePostgresTest
    with AcsJdbcTypes
    with AcsTables {

  override protected def mkStore(
      dsoParty: PartyId,
      acsStoreDescriptorUserVersion: Option[Long] = None,
      txLogStoreDescriptorUserVersion: Option[Long] = None,
  ): Future[ScanStore] = {
    val packageSignatures =
      ResourceTemplateDecoder.loadPackageSignaturesFromResources(
        DarResources.amulet.all ++
          DarResources.amuletNameService.all ++
          DarResources.dsoGovernance.all
      )
    implicit val templateJsonDecoder: TemplateJsonDecoder =
      new ResourceTemplateDecoder(packageSignatures, loggerFactory)

    for {
      store <- DbScanStore.create(
        key = ScanStore.Key(dsoParty),
        storage,
        loggerFactory,
        RetryProvider(loggerFactory, timeouts, FutureSupervisor.Noop, NoOpMetricsFactory),
        domainMigrationId,
        synchronizerId = dummyDomain,
        participantId = mkParticipantId("ScanStoreTest"),
        IngestionConfig(),
        new DbScanStoreMetrics(new NoOpMetricsFactory(), loggerFactory, timeouts),
        defaultLimit = HardLimit.tryCreate(Limit.DefaultMaxPageSize),
        acsStoreDescriptorUserVersion,
        txLogStoreDescriptorUserVersion,
      )(parallelExecutionContext, implicitly, implicitly, implicitly)
      initializeResult <- store.multiDomainAcsStore.testIngestionSink.initialize(
        mockLedgerConnection()
      )
      _ <- initializeResult match {
        case ResumeAtOffset(_) | UpdateHistoryInitAtLatestPrunedOffset => Future.unit
        case InitializeAcsAtLatestOffset =>
          store.multiDomainAcsStore.testIngestionSink.ingestAcs(
            nextOffset(),
            Seq.empty,
          )
        case InitializeAcsAtOffset(_) =>
          store.multiDomainAcsStore.testIngestionSink.ingestAcs(
            nextOffset(),
            Seq.empty,
          )
      }
      _ <- store.domains.ingestionSink.ingestConnectedDomains(
        Map(SynchronizerAlias.tryCreate(domain) -> dummyDomain)
      )
    } yield store
  }

  override def mkUpdateHistory(
      migrationId: Long,
      timeStart: CantonTimestamp,
      partitionRunwayDays: Int = 7,
  ): Future[UpdateHistory] = {
    for {
      kvStore <- ScanKeyValueStore(
        dsoParty,
        mkParticipantId("whatever"),
        storage.underlying,
        loggerFactory,
      )
      updateHistory <- UpdateHistory.create(
        storage.underlying, // not under test
        migrationId,
        "update_history_scan_store_test",
        StoreMemberId(mkParticipantId("whatever")),
        dsoParty,
        BackfillingRequirement.BackfillingNotRequired,
        internedStringStore(storage),
        kvStore,
        analyzableTimeWindowDuration = AnalyzableTimeWindowConfig.UnlimitedAtw,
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

  override protected def cleanDb(
      storage: DbStorage
  )(implicit traceContext: TraceContext): FutureUnlessShutdown[?] =
    for {
      _ <- resetAllAppTables(storage)
    } yield ()

  "listGovernanceLocksByKey" should {
    "find locks stored without the optional fields in the specification" in {
      val owner = userParty(1)
      val sv1 = new splice.governancelock.governancelockkind.GLK_SuperValidatorRightsOwner("sv1")
      val fullLock = governanceLock(owner, BigDecimal(10), kind = sv1)
      val vestingLock = governanceLock(
        owner,
        BigDecimal(20),
        kind = sv1,
        vestingEndTime = Some(Instant.now().plusSeconds(3600).truncatedTo(ChronoUnit.MICROS)),
      )
      val lockIds = Seq(fullLock, vestingLock).map(_.contractId.contractId)
      for {
        store <- mkStore()
        _ <- MonadUtil.sequentialTraverse(Seq(fullLock, vestingLock))(
          dummyDomain.create(_)(store.multiDomainAcsStore)
        )
        // Earlier releases stored the specification without these fields, not with `null`
        updated <- storage
          .update(
            sqlu"""
              update #${ScanTables.acsTableName}
              set create_arguments = create_arguments
                #- '{specification,value,controllers}'
                #- '{specification,value,vestingControllers}'
              where contract_id in (${lockIds(0)}, ${lockIds(1)})
                and ((create_arguments->'specification'->'value') - 'controllers' - 'vestingControllers')
                  <> (create_arguments->'specification'->'value')
            """,
            "removeSpecificationFields",
          )
          .failOnShutdownToAbortException("removeSpecificationFields")
        locksByKey <- MonadUtil.sequentialTraverse(Seq(fullLock, vestingLock)) { lock =>
          store.listGovernanceLocksByKey(
            new splice.governancelock.GovernanceLockKey(
              lock.payload.dso,
              lock.payload.owner,
              lock.payload.specification,
            ),
            PageLimit.tryCreate(10),
          )
        }
      } yield {
        updated shouldBe 2
        locksByKey.map(_.map(_.contract.contractId)) shouldBe
          Seq(Seq(fullLock.contractId), Seq(vestingLock.contractId))
      }
    }
  }

  "bigquery-replicated-tables.yaml" should {

    // Datastream adds a new Postgres column to staging, but the hourly
    // appends copy only the listed columns to production. Listed
    // columns that Postgres has dropped are allowed.
    "list every column of the tables replicated to BigQuery" in {
      val file = Paths.get(
        sys.env("SPLICE_ROOT"),
        "cluster/pulumi/common-sv/src/bigquery-replicated-tables.yaml",
      )
      val tables = yaml.parser
        .parse(Files.readString(file))
        .flatMap(_.as[Map[String, Json]])
        .fold(e => fail(s"$file: $e"), identity)
      // a column is a name or an object with a name and a since
      val listedColumns = tables.view.mapValues { table =>
        table.hcursor
          .downField("columns")
          .as[Seq[Json]]
          .fold(e => fail(s"$file: $e"), identity)
          .map(column =>
            column.asString
              .orElse(column.hcursor.downField("name").as[String].toOption)
              .getOrElse(fail(s"$file: not a column: $column"))
          )
          .toSet
      }.toMap
      for {
        dbColumns <- MonadUtil.sequentialTraverse(listedColumns.keys.toSeq.sorted) { table =>
          storage
            .query(
              sql"""
                select column_name
                from information_schema.columns
                where table_schema = current_schema and table_name = $table
              """.as[String],
              "bigQueryReplicatedTables.columns",
            )
            .failOnShutdownToAbortException("bigQueryReplicatedTables.columns")
            .map(table -> _.toSet)
        }
      } yield {
        forEvery(dbColumns) { case (table, columns) =>
          columns should not be empty withClue s"$table in scan's database"
          listedColumns(table) should contain allElementsOf columns withClue
            s"$table's columns in $file"
        }
      }
    }
  }

  "getTopValidatorLicenses" should {

    "return the top `limit` validator licenses by number of rounds collected" in {
      // total 1001
      val first = validatorLicense(
        userParty(9001),
        dsoParty,
        Some(new FaucetState(new Round(0), new Round(1000), 0L)),
      )
      // total 1000
      val almostFirst = validatorLicense(
        userParty(2),
        dsoParty,
        Some(new FaucetState(new Round(0), new Round(1000), 1L)),
      )
      // total 681
      val third = validatorLicense(
        userParty(2),
        dsoParty,
        Some(new FaucetState(new Round(700), new Round(1000), 20L)),
      )
      // total 2
      val outOfLimit = validatorLicense(
        userParty(6),
        dsoParty,
        Some(new FaucetState(new Round(999), new Round(1000), 0L)),
      )
      for {
        store <- mkStore()
        _ <- dummyDomain.create(outOfLimit)(store.multiDomainAcsStore)
        _ <- dummyDomain.create(almostFirst)(store.multiDomainAcsStore)
        _ <- dummyDomain.create(first)(store.multiDomainAcsStore)
        _ <- dummyDomain.create(third)(store.multiDomainAcsStore)
        result <- store.getTopValidatorLicenses(PageLimit.tryCreate(3))
      } yield result shouldBe Seq(first, almostFirst, third)
    }
  }

  "getValidatorFaucetsByValidator" should {

    "return the validator license of a specified validator" in {
      val alice = userParty(443)
      val aliceValidatorLicense = validatorLicense(
        alice,
        dsoParty,
        Some(new FaucetState(new Round(0), new Round(1000), 0L)),
      )
      val bob = userParty(444)
      val bobValidatorLicense = validatorLicense(
        bob,
        dsoParty,
        Some(new FaucetState(new Round(1), new Round(1001), 1L)),
      )
      val charles = userParty(445)
      val charlesValidatorLicense = validatorLicense(
        charles,
        dsoParty,
        Some(new FaucetState(new Round(3), new Round(1002), 2L)),
      )
      for {
        store <- mkStore()
        _ <- dummyDomain.create(bobValidatorLicense)(store.multiDomainAcsStore)
        _ <- dummyDomain.create(aliceValidatorLicense)(store.multiDomainAcsStore)
        _ <- dummyDomain.create(charlesValidatorLicense)(store.multiDomainAcsStore)
        result <- store.getValidatorLicenseByValidator(
          Vector(alice, bob)
        )
        withDuplicates <- store.getValidatorLicenseByValidator(
          Vector(alice, bob, alice, alice)
        )
      } yield {
        result should contain(aliceValidatorLicense)
        result should contain(bobValidatorLicense)
        result should not contain charlesValidatorLicense
        withDuplicates should contain theSameElementsAs result
      }
    }
  }
  "Changing the acsStoreDescriptorUserVersion" should {
    val alice = userParty(443)
    val aliceValidatorLicense = validatorLicense(
      alice,
      dsoParty,
      Some(new FaucetState(new Round(0), new Round(1000), 0L)),
    )

    "force re-ingestion of acs" in {
      for {
        // ingestion in these store tests is simulated by directly interacting with the ingestion sink (dummyDomain.create)
        // create store, ingest an update with aliceValidatorLicense
        store <- mkStore()
        _ <- dummyDomain.create(aliceValidatorLicense)(store.multiDomainAcsStore)
        result <- store.getValidatorLicenseByValidator(
          Vector(alice)
        )
        // create store again but now with new storeDescriptor userVersion, ingest an update with aliceValidatorLicense again
        storeReingest <- mkStore(dsoParty = dsoParty, acsStoreDescriptorUserVersion = Some(1L))
        // Below 'dummyDomain.create' would fail on the same storeId for aliceValidatorLicense without a new user version.
        // there is a unique constraint on (store_id, migration_id, contract_id) in the acs table (acs_store_template_sid_mid_cid) that would be violated.
        // Successfully creating the license again here proves that the store has switched to a new store descriptor.
        _ <- dummyDomain.create(aliceValidatorLicense)(storeReingest.multiDomainAcsStore)
        resultAfter <- storeReingest.getValidatorLicenseByValidator(
          Vector(alice)
        )
      } yield {
        result should contain(aliceValidatorLicense)
        resultAfter should contain(aliceValidatorLicense)
      }
    }
  }

  "Changing the txLogStoreDescriptorUserVersion" should {
    "force re-ingestion of txLog" in {
      val activeVoteRequest = voteRequest(
        requester = userParty(4),
        votes = (1 to 4)
          .map(n =>
            new Vote(
              userParty(n).toProtoPrimitive,
              true,
              new Reason("", ""),
              Optional.empty(),
            )
          ),
      )
      for {
        store <- mkStore()
        voteRequestContracts = mkVoteRequests() :+ activeVoteRequest
        _ <- assertListOfAllPastVoteRequestResults(voteRequestContracts, store)
        _ <- dummyDomain.create(activeVoteRequest)(store.multiDomainAcsStore)
        // create the store with a new txLogStoreDescriptorUserVersion and
        // check that it has acs entries but no txLog entries of the previous store
        // this proves that the store descriptor has changed and a new storeId is used.
        storeReingest <- mkStore(
          dsoParty = dsoParty,
          txLogStoreDescriptorUserVersion = Some(1L),
        )
      } yield {
        // new store should not have txLog entry from previous store
        // because ingestion in these store tests is simulated by directly interacting with the ingestion sink
        storeReingest
          .listVoteRequestResults(
            VoteResultsFilters(actionName = Some("AddSv"), accepted = Some(true)),
            PageLimit.tryCreate(1),
          )
          .futureValue
          .resultsInPage
          .toList should have size 0
        // should have the active acs entry
        storeReingest.listVoteRequests().futureValue.toList should contain(activeVoteRequest)
      }
    }
  }

  "stripNulls" should {
    import DbScanStore.stripNulls

    "drop top-level nulls in objects" in {
      stripNulls(Json.obj("a" := "b", "c" := Json.Null, "d" := 1, "e" := Json.Null)) shouldBe
        Json.obj("a" := "b", "d" := 1)
    }

    "drop nested nulls in objects" in {
      stripNulls(Json.obj("a" := Json.obj("b" := "c", "d" := Json.Null))) shouldBe
        Json.obj("a" := Json.obj("b" := "c"))
    }

    "drop nulls in objects within arrays" in {
      stripNulls(Json.obj("a" := Json.arr(Json.obj("b" := "c", "d" := Json.Null)))) shouldBe
        Json.obj("a" := Json.arr(Json.obj("b" := "c")))
    }

    "preserve nulls in arrays" in {
      val json = Json.obj("a" := Json.arr(Json.Null))
      stripNulls(json) shouldBe json
    }
  }
}
