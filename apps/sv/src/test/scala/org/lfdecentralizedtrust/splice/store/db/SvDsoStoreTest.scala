package org.lfdecentralizedtrust.splice.store.db

import cats.data.NonEmptyList
import com.daml.ledger.javaapi.data.codegen.ContractId
import com.daml.metrics.api.noop.NoOpMetricsFactory
import com.digitalasset.canton.concurrent.FutureSupervisor
import com.digitalasset.canton.config.NonNegativeFiniteDuration
import com.digitalasset.canton.crypto.Fingerprint
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.lifecycle.FutureUnlessShutdown
import com.digitalasset.canton.resource.DbStorage
import com.digitalasset.canton.topology.*
import com.digitalasset.canton.tracing.TraceContext
import com.digitalasset.canton.util.MonadUtil
import com.digitalasset.canton.{HasActorSystem, HasExecutionContext, SynchronizerAlias}
import org.lfdecentralizedtrust.splice.automation.MultiDomainExpiredContractTrigger.ListExpiredContracts
import org.lfdecentralizedtrust.splice.codegen.java.da.time.types.RelTime
import org.lfdecentralizedtrust.splice.codegen.java.splice
import org.lfdecentralizedtrust.splice.codegen.java.splice.api.token.{allocationv2, holdingv2}
import org.lfdecentralizedtrust.splice.codegen.java.splice.api.token.metadatav1.Metadata
import org.lfdecentralizedtrust.splice.codegen.java.splice.amuletrules.{
  AmuletRules_MiningRound_Archive,
  AppTransferContext,
}
import org.lfdecentralizedtrust.splice.codegen.java.splice.ans.*
import org.lfdecentralizedtrust.splice.codegen.java.splice.cometbft.CometBftConfigLimits
import org.lfdecentralizedtrust.splice.codegen.java.splice.amulet.dedicatedsynchronizer.{
  DedicatedSynchronizer,
  DedicatedSynchronizerConfig,
}
import org.lfdecentralizedtrust.splice.codegen.java.splice.decentralizedsynchronizer.MemberTraffic
import org.lfdecentralizedtrust.splice.codegen.java.splice.dso.decentralizedsynchronizer.{
  DsoDecentralizedSynchronizerConfig,
  SynchronizerNodeConfigLimits,
}
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.*
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.actionrequiringconfirmation.{
  ARC_AmuletRules,
  ARC_AnsEntryContext,
  ARC_DsoRules,
}
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.amuletrules_actionrequiringconfirmation.CRARC_MiningRound_Archive
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.ansentrycontext_actionrequiringconfirmation.{
  ANSRARC_CollectInitialEntryPayment,
  ANSRARC_RejectEntryInitialPayment,
}
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.dsorules_actionrequiringconfirmation.{
  SRARC_AddSv,
  SRARC_CreateFeaturedAppConfigUpdateInstruction,
  SRARC_CreateUnallocatedUnclaimedActivityRecord,
  SRARC_GrantFeaturedAppRight,
  SRARC_OffboardSv,
}
import org.lfdecentralizedtrust.splice.codegen.java.da.types.Tuple2
import org.lfdecentralizedtrust.splice.codegen.java.splice.round.OpenMiningRound
import org.lfdecentralizedtrust.splice.codegen.java.splice.svonboarding.{
  SvOnboardingConfirmed,
  SvOnboardingRequest,
}
import org.lfdecentralizedtrust.splice.codegen.java.splice.types.Round
import org.lfdecentralizedtrust.splice.codegen.java.splice.wallet.payment.{PaymentAmount, Unit}
import org.lfdecentralizedtrust.splice.codegen.java.splice.wallet.subscriptions.*
import org.lfdecentralizedtrust.splice.config.IngestionConfig
import org.lfdecentralizedtrust.splice.environment.{DarResources, RetryProvider}
import org.lfdecentralizedtrust.splice.store.MultiDomainAcsStore.QueryResult
import org.lfdecentralizedtrust.splice.store.db.AcsJdbcTypes.StoreMemberId
import org.lfdecentralizedtrust.splice.store.{
  HardLimit,
  InMemoryUnavailablePartiesStore,
  Limit,
  MiningRoundsStore,
  PageLimit,
  StoreTestBase,
  UnavailablePartiesStore,
}
import org.lfdecentralizedtrust.splice.sv.store.SvDsoStore.{IdleAnsSubscription, RoundBatch}
import org.lfdecentralizedtrust.splice.sv.store.db.DbSvDsoStore
import org.lfdecentralizedtrust.splice.sv.store.{
  FeaturedAppUnderlockConfig,
  FeaturedAppUnderlockStatus,
  SvDsoStore,
  SvStore,
}
import org.lfdecentralizedtrust.splice.sv.util.{FeaturedAppRightValidator, SvUtil}
import org.lfdecentralizedtrust.splice.util.{
  AssignedContract,
  Contract,
  ResourceTemplateDecoder,
  SwitchOverTimes,
  TemplateJsonDecoder,
}

import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.{Collections, Optional}
import scala.concurrent.Future
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*
import scala.util.Random

abstract class SvDsoStoreTest extends StoreTestBase with HasExecutionContext {

  def ops(ps: PartyId*): Option[Seq[PartyId]] = Some(ps.toSeq)

  "SvDsoStore" should {

    def offsetFreeLookupTest[TCid <: ContractId[T], T, C <: Contract.Has[TCid, T]](
        create: => Contract[TCid, T],
        noise: => Seq[Contract[TCid, T]],
    )(
        fetch: SvDsoStore => Future[Option[C]]
    ) = "return the entry if found" in {
      val created = create
      for {
        store <- mkStore()
        _ <- dummyDomain.create(created)(store.multiDomainAcsStore)
        _ <- MonadUtil.sequentialTraverse(noise)(dummyDomain.create(_)(store.multiDomainAcsStore))
        result <- fetch(store)
      } yield result.map(_.contract) should be(Some(created))
    }

    def lookupTests[TCid <: ContractId[T], T, C <: Contract.Has[TCid, T]](
        name: String
    )(create: => Contract[TCid, T], noise: => Seq[Contract[TCid, T]] = Seq.empty)(
        fetch: SvDsoStore => Future[QueryResult[Option[C]]]
    ) = {
      s"$name" should {

        "return only the offset if there's none" in {
          for {
            store <- mkStore()
            result <- fetch(store)
          } yield result should be(QueryResult(acsOffset, None))
        }

        offsetFreeLookupTest(create, noise)(fetch andThen (_ map (_.value)))
      }
    }

    lookupTests("lookupDsoRulesWithOffset")(dsoRules())(_.lookupDsoRulesWithStateWithOffset())
    lookupTests("lookupAmuletRulesWithOffset")(amuletRules())(_.lookupAmuletRulesWithOffset())
    lookupTests("lookupAnsRulesWithOffset")(ansRules())(
      _.lookupAnsRulesWithOffset()
    )
    lookupTests("lookupConfirmationByActionWithOffset")(
      create = confirmation(1, addUser666Action),
      noise = Seq(
        confirmation(2, addUser667Action),
        confirmation(3, removeUserAction),
      ),
    )(_.lookupConfirmationByActionWithOffset(storeSvParty, addUser666Action))
    "lookupConfirmationByActionWithOffset" should {
      "find a confirmation whose action has an equal number written with a different scale" in {
        def action(amount: String) = new ARC_DsoRules(
          new SRARC_CreateUnallocatedUnclaimedActivityRecord(
            new DsoRules_CreateUnallocatedUnclaimedActivityRecord(
              userParty(1).toProtoPrimitive,
              new java.math.BigDecimal(amount),
              "reason",
              Instant.EPOCH,
            )
          )
        )
        val stored = confirmation(1, action("1.0"))
        for {
          store <- mkStore()
          _ <- dummyDomain.create(stored)(store.multiDomainAcsStore)
          result <- store.lookupConfirmationByActionWithOffset(
            storeSvParty,
            action("1.0000000000"),
          )
        } yield result.value.map(_.contractId) shouldBe Some(stored.contractId)
      }
    }
    lookupTests("lookupSvOnboardingRequestByTokenWithOffset")(
      create = svOnboardingRequest("good", userParty(1), "good-pid", "good"),
      noise = Seq(
        svOnboardingRequest("bad", userParty(2), "bad-pid", "bad")
      ),
    )(_.lookupSvOnboardingRequestByTokenWithOffset("good"))
    lookupTests("lookupSvOnboardingRequestByCandidateParty")(
      create = svOnboardingRequest("good", userParty(1), "good-pid", "good"),
      noise = Seq(
        svOnboardingRequest("bad", userParty(2), "bad-pid", "bad")
      ),
    )(
      _.lookupSvOnboardingRequestByCandidateParty(userParty(1)).map(
        QueryResult(acsOffset, _)
      )
    )
    lookupTests("lookupSvOnboardingRequestByCandidateName")(
      create = svOnboardingRequest("good", userParty(1), "good-pid", "good"),
      noise = Seq(
        svOnboardingRequest("bad", userParty(2), "bad-pid", "bad")
      ),
    )(
      _.lookupSvOnboardingRequestByCandidateName("good").map(
        QueryResult(acsOffset, _)
      )
    )
    "listExpiredVestingLocks" should {

      "return locks past their endTime, and never those of another DSO" in {
        val dsoLock = governanceLock(
          userParty(1),
          amount = BigDecimal(10),
          vestingEndTime = Some(time(2).toInstant),
        )
        val laterDsoLock = governanceLock(
          userParty(2),
          amount = BigDecimal(20),
          vestingEndTime = Some(time(4).toInstant),
        )
        // 'dso' party of 'otherDsoLock' is different than the one used in
        // 'mkStore()' below. Thus, 'otherDsoLock' should never be ingested and
        // must not be discoverable using listExpiredVestingLocks even than time
        // is greater than 'otherDsoLock(endTime)'.
        val otherDsoLock = governanceLock(
          userParty(3),
          amount = BigDecimal(30),
          vestingEndTime = Some(time(2).toInstant),
          dso = userParty(4),
        )
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(Seq(dsoLock, laterDsoLock, otherDsoLock))(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
        } yield {
          def cidsAt(t: CantonTimestamp) = store
            .listExpiredVestingLocks(None)(t, PageLimit.tryCreate(10))(TraceContext.empty)
            .futureValue
            .map(_.contract.contractId)

          cidsAt(time(1)) should be(empty)
          // 'contract_expires_at < now' is strict: a lock is not expired at its own endTime.
          cidsAt(time(2)) should be(empty)
          cidsAt(time(3)) should contain theSameElementsAs Seq(dsoLock.contractId)
          cidsAt(time(5)) should contain theSameElementsAs Seq(
            dsoLock.contractId,
            laterDsoLock.contractId,
          )
        }
      }

      unavailablePartiesStores.foreach { case (storeKind, mkUnavailablePartiesStore) =>
        s"respects ignored parties ($storeKind)" in {
          val party1 = userParty(1)
          val party2 = userParty(2)
          val party1Lock =
            governanceLock(
              party1,
              amount = BigDecimal(10),
              vestingEndTime = Some(time(2).toInstant),
            )
          val party2Lock =
            governanceLock(
              party2,
              amount = BigDecimal(20),
              vestingEndTime = Some(time(2).toInstant),
            )
          for {
            store <- mkStore()
            _ <- MonadUtil.sequentialTraverse(Seq(party1Lock, party2Lock))(
              dummyDomain.create(_)(store.multiDomainAcsStore)
            )
          } yield {
            def cids(ignored: Option[UnavailablePartiesStore]) = store
              .listExpiredVestingLocks(ignored)(time(3), PageLimit.tryCreate(10))(
                TraceContext.empty
              )
              .futureValue
              .map(_.contract.contractId)
            def cidsIgnoring(ignored: Set[PartyId]) =
              cids(Some(mkUnavailablePartiesStore(ignored).futureValue))

            cids(None) should contain theSameElementsAs Seq(
              party1Lock.contractId,
              party2Lock.contractId,
            )
            // An empty ignore list must not filter anything out.
            cidsIgnoring(Set.empty) should contain theSameElementsAs
              Seq(party1Lock.contractId, party2Lock.contractId)
            cidsIgnoring(Set(party1)) should contain theSameElementsAs
              Seq(party2Lock.contractId)
            cidsIgnoring(Set(party2)) should contain theSameElementsAs
              Seq(party1Lock.contractId)
            cidsIgnoring(Set(party1, party2)) should be(empty)
            // The DSO party is a signatory on every lock but is not the `owner`, so ignoring it
            // must not filter anything out.
            cidsIgnoring(Set(dsoParty)) should contain theSameElementsAs
              Seq(party1Lock.contractId, party2Lock.contractId)
          }
        }

        s"respects ignored custom vesting controllers ($storeKind)" in {
          val owner = userParty(1)
          val customController = userParty(2)
          // The controller is in the second controller set
          val controlledLock = governanceLock(
            owner,
            amount = BigDecimal(10),
            vestingEndTime = Some(time(2).toInstant),
            vestingControllers = Some(Seq(Seq(owner), Seq(customController))),
          )
          val otherLock =
            governanceLock(
              userParty(3),
              amount = BigDecimal(20),
              vestingEndTime = Some(time(2).toInstant),
            )
          for {
            store <- mkStore()
            _ <- MonadUtil.sequentialTraverse(Seq(controlledLock, otherLock))(
              dummyDomain.create(_)(store.multiDomainAcsStore)
            )
          } yield {
            def cidsIgnoring(ignored: Set[PartyId]) = store
              .listExpiredVestingLocks(Some(mkUnavailablePartiesStore(ignored).futureValue))(
                time(3),
                PageLimit.tryCreate(10),
              )(TraceContext.empty)
              .futureValue
              .map(_.contract.contractId)

            cidsIgnoring(Set(customController)) should contain theSameElementsAs Seq(
              otherLock.contractId
            )
            // A party that controls no lock must not filter anything out.
            cidsIgnoring(Set(userParty(9))) should contain theSameElementsAs
              Seq(controlledLock.contractId, otherLock.contractId)
          }
        }

        s"respects an ignored provider only if they observe the lock ($storeKind)" in {
          val provider = userParty(1)
          def faLock(owner: PartyId, featuredAppProviderIsObserver: Option[Boolean]) =
            governanceLock(
              owner,
              amount = BigDecimal(10),
              kind = new splice.governancelock.governancelockkind.GLK_FeaturedApp(
                provider.toProtoPrimitive
              ),
              vestingEndTime = Some(time(2).toInstant),
              featuredAppProviderIsObserver = featuredAppProviderIsObserver,
            )
          // Locks created before `featuredAppProviderIsObserver` was added have the provider
          // as an observer.
          val legacyLock = faLock(userParty(2), None)
          val observedLock = faLock(userParty(3), Some(true))
          val unobservedLock = faLock(userParty(4), Some(false))
          for {
            store <- mkStore()
            _ <- MonadUtil.sequentialTraverse(Seq(legacyLock, observedLock, unobservedLock))(
              dummyDomain.create(_)(store.multiDomainAcsStore)
            )
          } yield {
            def cidsIgnoring(ignored: Set[PartyId]) = store
              .listExpiredVestingLocks(Some(mkUnavailablePartiesStore(ignored).futureValue))(
                time(3),
                PageLimit.tryCreate(10),
              )(TraceContext.empty)
              .futureValue
              .map(_.contract.contractId)

            cidsIgnoring(Set(provider)) should contain theSameElementsAs Seq(
              unobservedLock.contractId
            )
            // A party that is not involved must not filter anything out.
            cidsIgnoring(Set(userParty(9))) should contain theSameElementsAs
              Seq(legacyLock, observedLock, unobservedLock).map(_.contractId)
          }
        }
      }

    }

    "listFeaturedAppRightsPastUnderlockDeadline" should {

      "return suspended rights past their underlockPermanentAt" in {
        val suspended =
          featuredAppRight(userParty(1), underlockPermanentAt = Some(time(2).toInstant))
        val laterSuspended =
          featuredAppRight(userParty(2), underlockPermanentAt = Some(time(4).toInstant))
        val notSuspended = featuredAppRight(userParty(3))
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(Seq(suspended, laterSuspended, notSuspended))(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
        } yield {
          def cidsAt(t: CantonTimestamp) = store
            .listFeaturedAppRightsPastUnderlockDeadline(None)(t, PageLimit.tryCreate(10))(
              TraceContext.empty
            )
            .futureValue
            .map(_.contract.contractId)

          cidsAt(time(1)) should be(empty)
          cidsAt(time(2)) should be(empty)
          cidsAt(time(3)) should contain theSameElementsAs Seq(suspended.contractId)
          cidsAt(time(5)) should contain theSameElementsAs Seq(
            suspended.contractId,
            laterSuspended.contractId,
          )
        }
      }

      "respect ignored parties" in {
        val party1 = userParty(1)
        val party2 = userParty(2)
        val party1Right = featuredAppRight(party1, underlockPermanentAt = Some(time(2).toInstant))
        val party2Right = featuredAppRight(party2, underlockPermanentAt = Some(time(2).toInstant))
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(Seq(party1Right, party2Right))(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
        } yield {
          def cidsIgnoring(ignored: Set[PartyId]) = store
            .listFeaturedAppRightsPastUnderlockDeadline(
              Some(new InMemoryUnavailablePartiesStore(ignored))
            )(time(3), PageLimit.tryCreate(10))(TraceContext.empty)
            .futureValue
            .map(_.contract.contractId)

          cidsIgnoring(Set.empty) should contain theSameElementsAs
            Seq(party1Right.contractId, party2Right.contractId)
          cidsIgnoring(Set(party1)) should contain theSameElementsAs Seq(party2Right.contractId)
          cidsIgnoring(Set(party1, party2)) should be(empty)
          // The DSO party is a stakeholder of every right but is not the `provider`
          cidsIgnoring(Set(dsoParty)) should contain theSameElementsAs
            Seq(party1Right.contractId, party2Right.contractId)
        }
      }

    }

    def testListExpiredGovernanceLockSubstitutionsOrTransfers[TCid <: ContractId[T], T](
        makeProposal: (
            PartyId,
            PartyId,
            Instant,
            splice.governancelock.GovernanceLockSpecification,
        ) => Contract[TCid, T],
        listProposals: (
            SvDsoStore,
            Option[UnavailablePartiesStore],
        ) => ListExpiredContracts[TCid, T],
    ) = {
      unavailablePartiesStores.foreach { case (storeKind, mkUnavailablePartiesStore) =>
        s"respects ignored custom controllers ($storeKind)" in {
          val svKind =
            new splice.governancelock.governancelockkind.GLK_SuperValidatorRightsOwner("sv1")
          val substitutionController = userParty(7)
          // Controllers of the full lock that do not control the substitution/transfer
          val vestingController = userParty(8)
          val unlockController = userParty(9)
          val fullLockVestingController = userParty(10)
          // A full lock is controlled by its substitution controllers
          val fullLockProposal = makeProposal(
            userParty(1),
            userParty(2),
            time(2).toInstant,
            fullLockSpecification(
              svKind,
              unlockControllers = Some(Seq(Seq(unlockController))),
              substitutionControllers = Some(Seq(Seq(substitutionController))),
              vestingControllers = Some(Seq(Seq(fullLockVestingController))),
            ),
          )
          // A vesting lock is controlled by its vesting controllers
          val vestingLockProposal = makeProposal(
            userParty(3),
            userParty(4),
            time(2).toInstant,
            vestingLockSpecification(
              svKind,
              endTime = time(5).toInstant,
              vestingControllers = Some(Seq(Seq(vestingController))),
            ),
          )
          val otherProposal = makeProposal(
            userParty(5),
            userParty(6),
            time(2).toInstant,
            fullLockSpecification(svKind),
          )
          for {
            store <- mkStore()
            _ <- dummyDomain.create(dsoRules())(store.multiDomainAcsStore)
            _ <- MonadUtil.sequentialTraverse(
              Seq(fullLockProposal, vestingLockProposal, otherProposal)
            )(dummyDomain.create(_)(store.multiDomainAcsStore))
          } yield {
            def cidsIgnoring(ignored: Set[PartyId]) =
              listProposals(
                store,
                Some(new InMemoryUnavailablePartiesStore(ignored)),
              )(time(3), PageLimit.tryCreate(10))(TraceContext.empty).futureValue
                .map(_.contract.contractId)

            cidsIgnoring(Set(substitutionController)) should contain theSameElementsAs
              Seq(vestingLockProposal.contractId, otherProposal.contractId)
            cidsIgnoring(Set(vestingController)) should contain theSameElementsAs
              Seq(fullLockProposal.contractId, otherProposal.contractId)
            cidsIgnoring(Set(substitutionController, vestingController)) should
              contain theSameElementsAs Seq(otherProposal.contractId)
            // The unlock and vesting controllers of a full lock do not observe the
            // substitution/transfer, so ignoring them must not filter anything out.
            cidsIgnoring(Set(unlockController, fullLockVestingController)) should
              contain theSameElementsAs Seq(
                fullLockProposal.contractId,
                vestingLockProposal.contractId,
                otherProposal.contractId,
              )
          }
        }
      }
    }

    "listExpiredGovernanceLockTransfers" should {

      "return proposals past their expiresAt, and never those of another DSO" in {
        val dsoTransfer = governanceLockTransfer(userParty(1), userParty(2), time(2).toInstant)
        val laterDsoTransfer = governanceLockTransfer(userParty(1), userParty(3), time(4).toInstant)
        // The 'dso' party differs from the one 'mkStore()' uses below, so this
        // proposal is never ingested and must not show up even past its expiry.
        val otherDsoTransfer =
          governanceLockTransfer(userParty(5), userParty(6), time(2).toInstant, dso = userParty(4))
        for {
          store <- mkStore()
          _ <- dummyDomain.create(dsoRules())(store.multiDomainAcsStore)
          _ <- MonadUtil.sequentialTraverse(
            Seq(dsoTransfer, laterDsoTransfer, otherDsoTransfer)
          )(dummyDomain.create(_)(store.multiDomainAcsStore))
        } yield {
          def cidsAt(t: CantonTimestamp) = store
            .listExpiredGovernanceLockTransfers(None)(t, PageLimit.tryCreate(10))(
              TraceContext.empty
            )
            .futureValue
            .map(_.contract.contractId)

          cidsAt(time(1)) should be(empty)
          // 'contract_expires_at < now' is strict: a proposal is not expired at its own expiresAt.
          cidsAt(time(2)) should be(empty)
          cidsAt(time(3)) should contain theSameElementsAs Seq(dsoTransfer.contractId)
          cidsAt(time(5)) should contain theSameElementsAs Seq(
            dsoTransfer.contractId,
            laterDsoTransfer.contractId,
          )
        }
      }

      "respects ignored parties, for both the sender and the receiver" in {
        val sender = userParty(1)
        val receiver = userParty(2)
        val transfer = governanceLockTransfer(sender, receiver, time(2).toInstant)
        // A second proposal sharing neither party, so that ignoring `sender` or
        // `receiver` is shown to filter only the first one.
        val otherTransfer =
          governanceLockTransfer(userParty(3), userParty(4), time(2).toInstant)
        for {
          store <- mkStore()
          _ <- dummyDomain.create(dsoRules())(store.multiDomainAcsStore)
          _ <- MonadUtil.sequentialTraverse(Seq(transfer, otherTransfer))(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
        } yield {
          def cidsIgnoring(ignored: Set[PartyId]) = store
            .listExpiredGovernanceLockTransfers(
              Some(new InMemoryUnavailablePartiesStore(ignored))
            )(time(3), PageLimit.tryCreate(10))(TraceContext.empty)
            .futureValue
            .map(_.contract.contractId)

          // An empty ignore list must not filter anything out.
          cidsIgnoring(Set.empty) should contain theSameElementsAs
            Seq(transfer.contractId, otherTransfer.contractId)
          cidsIgnoring(Set(sender)) should contain theSameElementsAs Seq(otherTransfer.contractId)
          cidsIgnoring(Set(receiver)) should contain theSameElementsAs Seq(otherTransfer.contractId)
          // The DSO party is a signatory on both but is neither sender nor
          // receiver, so ignoring it must not filter anything out.
          cidsIgnoring(Set(dsoParty)) should contain theSameElementsAs
            Seq(transfer.contractId, otherTransfer.contractId)
        }
      }

      testListExpiredGovernanceLockSubstitutionsOrTransfers(
        (sender, receiver, expiresAt, spec) =>
          governanceLockTransfer(sender, receiver, expiresAt, sourceSpecification = spec),
        _.listExpiredGovernanceLockTransfers(_),
      )

    }

    "listExpiredGovernanceLockSubstitutions" should {

      "return proposals past their expiresAt, and never those of another DSO" in {
        val dsoSubstitution =
          governanceLockSubstitution(userParty(1), userParty(2), time(2).toInstant)
        val laterDsoSubstitution =
          governanceLockSubstitution(userParty(1), userParty(3), time(4).toInstant)
        // The 'dso' party differs from the one 'mkStore()' uses below, so this
        // proposal is never ingested and must not show up even past its expiry.
        val otherDsoSubstitution =
          governanceLockSubstitution(
            userParty(5),
            userParty(6),
            time(2).toInstant,
            dso = userParty(4),
          )
        for {
          store <- mkStore()
          _ <- dummyDomain.create(dsoRules())(store.multiDomainAcsStore)
          _ <- MonadUtil.sequentialTraverse(
            Seq(dsoSubstitution, laterDsoSubstitution, otherDsoSubstitution)
          )(dummyDomain.create(_)(store.multiDomainAcsStore))
        } yield {
          def cidsAt(t: CantonTimestamp) = store
            .listExpiredGovernanceLockSubstitutions(None)(t, PageLimit.tryCreate(10))(
              TraceContext.empty
            )
            .futureValue
            .map(_.contract.contractId)

          cidsAt(time(1)) should be(empty)
          // 'contract_expires_at < now' is strict: a proposal is not expired at its own expiresAt.
          cidsAt(time(2)) should be(empty)
          cidsAt(time(3)) should contain theSameElementsAs Seq(dsoSubstitution.contractId)
          cidsAt(time(5)) should contain theSameElementsAs Seq(
            dsoSubstitution.contractId,
            laterDsoSubstitution.contractId,
          )
        }
      }

      unavailablePartiesStores.foreach { case (storeKind, mkUnavailablePartiesStore) =>
        s"respects ignored parties, for both the proposer and the lock owner ($storeKind)" in {
          val proposer = userParty(1)
          val lockOwner = userParty(2)
          val substitution = governanceLockSubstitution(proposer, lockOwner, time(2).toInstant)
          // A second proposal sharing neither party, so that ignoring `proposer` or
          // `lockOwner` is shown to filter only the first one.
          val otherSubstitution =
            governanceLockSubstitution(userParty(3), userParty(4), time(2).toInstant)
          for {
            store <- mkStore()
            _ <- dummyDomain.create(dsoRules())(store.multiDomainAcsStore)
            _ <- MonadUtil.sequentialTraverse(Seq(substitution, otherSubstitution))(
              dummyDomain.create(_)(store.multiDomainAcsStore)
            )
          } yield {
            def cidsIgnoring(ignored: Set[PartyId]) = store
              .listExpiredGovernanceLockSubstitutions(
                Some(mkUnavailablePartiesStore(ignored).futureValue)
              )(time(3), PageLimit.tryCreate(10))(TraceContext.empty)
              .futureValue
              .map(_.contract.contractId)

            // An empty ignore list must not filter anything out.
            cidsIgnoring(Set.empty) should contain theSameElementsAs
              Seq(substitution.contractId, otherSubstitution.contractId)
            cidsIgnoring(Set(proposer)) should contain theSameElementsAs
              Seq(otherSubstitution.contractId)
            cidsIgnoring(Set(lockOwner)) should contain theSameElementsAs
              Seq(otherSubstitution.contractId)
            // The DSO party is a signatory on both but is neither the proposer nor
            // the lock owner, so ignoring it must not filter anything out.
            cidsIgnoring(Set(dsoParty)) should contain theSameElementsAs
              Seq(substitution.contractId, otherSubstitution.contractId)
          }
        }

        s"respects an ignored featured app provider who observes the target lock ($storeKind)" in {
          val provider = userParty(1)
          val faSpecification = fullLockSpecification(
            new splice.governancelock.governancelockkind.GLK_FeaturedApp(provider.toProtoPrimitive)
          )
          // Without `proposers`, the provider observes the target lock.
          val observedSubstitution = governanceLockSubstitution(
            userParty(2),
            userParty(3),
            time(2).toInstant,
            targetSpecification = faSpecification,
          )
          // With `proposers`, the provider does not observe the target lock.
          val unobservedSubstitution = governanceLockSubstitution(
            userParty(4),
            userParty(5),
            time(2).toInstant,
            targetSpecification = faSpecification,
            proposers = Some(Seq(userParty(4))),
          )
          // An SV lock has no provider, so its subject never matches an ignored party.
          val svSubstitution =
            governanceLockSubstitution(userParty(4), userParty(5), time(2).toInstant)
          for {
            store <- mkStore()
            _ <- dummyDomain.create(dsoRules())(store.multiDomainAcsStore)
            _ <- MonadUtil.sequentialTraverse(
              Seq(observedSubstitution, unobservedSubstitution, svSubstitution)
            )(dummyDomain.create(_)(store.multiDomainAcsStore))
          } yield {
            def cidsIgnoring(ignored: Set[PartyId]) = store
              .listExpiredGovernanceLockSubstitutions(
                Some(mkUnavailablePartiesStore(ignored).futureValue)
              )(time(3), PageLimit.tryCreate(10))(TraceContext.empty)
              .futureValue
              .map(_.contract.contractId)

            cidsIgnoring(Set(provider)) should contain theSameElementsAs
              Seq(unobservedSubstitution, svSubstitution).map(_.contractId)
            // A party that is not involved must not filter anything out.
            cidsIgnoring(Set(userParty(9))) should contain theSameElementsAs
              Seq(observedSubstitution, unobservedSubstitution, svSubstitution).map(_.contractId)
          }
        }
      }

      testListExpiredGovernanceLockSubstitutionsOrTransfers(
        (proposer, lockOwner, expiresAt, spec) =>
          governanceLockSubstitution(proposer, lockOwner, expiresAt, targetSpecification = spec),
        _.listExpiredGovernanceLockSubstitutions(_),
      )

    }

    "listExpiredUnlockProposals" should {

      "return proposals past their expiresAt, and never those of another DSO" in {
        val owner = userParty(1)
        val dsoProposal =
          unlockProposal(owner, 10, Instant.EPOCH, NonEmptyList.one(owner), time(2).toInstant)
        val laterDsoProposal =
          unlockProposal(owner, 10, Instant.EPOCH, NonEmptyList.one(owner), time(4).toInstant)
        // The 'dso' party differs from the one 'mkStore()' uses below, so this
        // proposal is never ingested and must not show up even past its expiry.
        val otherDsoProposal = unlockProposal(
          owner,
          10,
          Instant.EPOCH,
          NonEmptyList.one(owner),
          time(2).toInstant,
          dso = userParty(4),
        )
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(
            Seq(dsoProposal, laterDsoProposal, otherDsoProposal)
          )(dummyDomain.create(_)(store.multiDomainAcsStore))
        } yield {
          def cidsAt(t: CantonTimestamp) = store
            .listExpiredUnlockProposals(None)(t, PageLimit.tryCreate(10))(TraceContext.empty)
            .futureValue
            .map(_.contract.contractId)

          cidsAt(time(1)) should be(empty)
          // 'contract_expires_at < now' is strict: a proposal is not expired at its own expiresAt.
          cidsAt(time(2)) should be(empty)
          cidsAt(time(3)) should contain theSameElementsAs Seq(dsoProposal.contractId)
          cidsAt(time(5)) should contain theSameElementsAs Seq(
            dsoProposal.contractId,
            laterDsoProposal.contractId,
          )
        }
      }

      unavailablePartiesStores.foreach { case (storeKind, mkUnavailablePartiesStore) =>
        s"respects ignored owners and unlock controllers ($storeKind)" in {
          val owner = userParty(1)
          val provider = userParty(2)
          val unlockController = userParty(3)
          val substitutionController = userParty(4)
          val ownerProposal =
            unlockProposal(owner, 10, Instant.EPOCH, NonEmptyList.one(owner), time(2).toInstant)
          val faProposal = unlockProposal(
            userParty(5),
            10,
            Instant.EPOCH,
            NonEmptyList.one(userParty(5)),
            time(2).toInstant,
            fullSpec = fullLockSpecification(
              new splice.governancelock.governancelockkind.GLK_FeaturedApp(
                provider.toProtoPrimitive
              )
            ).fullLockSpecificationValue,
          )
          val controlledProposal = unlockProposal(
            userParty(6),
            10,
            Instant.EPOCH,
            NonEmptyList.one(unlockController),
            time(2).toInstant,
            fullSpec = fullLockSpecification(
              new splice.governancelock.governancelockkind.GLK_SuperValidatorRightsOwner("sv1"),
              unlockControllers = Some(Seq(Seq(userParty(6)), Seq(unlockController))),
              substitutionControllers = Some(Seq(Seq(substitutionController))),
            ).fullLockSpecificationValue,
          )
          val allProposals = Seq(ownerProposal, faProposal, controlledProposal)
          for {
            store <- mkStore()
            _ <- MonadUtil.sequentialTraverse(allProposals)(
              dummyDomain.create(_)(store.multiDomainAcsStore)
            )
          } yield {
            def cidsIgnoring(ignored: Set[PartyId]) = store
              .listExpiredUnlockProposals(Some(mkUnavailablePartiesStore(ignored).futureValue))(
                time(3),
                PageLimit.tryCreate(10),
              )(TraceContext.empty)
              .futureValue
              .map(_.contract.contractId)

            cidsIgnoring(Set.empty) should contain theSameElementsAs allProposals.map(_.contractId)
            cidsIgnoring(Set(owner)) should contain theSameElementsAs
              Seq(faProposal.contractId, controlledProposal.contractId)
            cidsIgnoring(Set(unlockController)) should contain theSameElementsAs
              Seq(ownerProposal.contractId, faProposal.contractId)
            cidsIgnoring(
              Set(provider, substitutionController, dsoParty)
            ) should contain theSameElementsAs
              allProposals.map(_.contractId)
          }
        }
      }

    }

    "listExpiredWithdrawVestedFundsProposals" should {

      "return proposals past their expiresAt, and never those of another DSO" in {
        val owner = userParty(1)
        val dsoProposal = withdrawVestedFundsProposal(
          owner,
          Instant.EPOCH,
          NonEmptyList.one(owner),
          time(2).toInstant,
        )
        val laterDsoProposal = withdrawVestedFundsProposal(
          owner,
          Instant.EPOCH,
          NonEmptyList.one(owner),
          time(4).toInstant,
        )
        // The 'dso' party differs from the one 'mkStore()' uses below, so this
        // proposal is never ingested and must not show up even past its expiry.
        val otherDsoProposal = withdrawVestedFundsProposal(
          owner,
          Instant.EPOCH,
          NonEmptyList.one(owner),
          time(2).toInstant,
          dso = userParty(4),
        )
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(
            Seq(dsoProposal, laterDsoProposal, otherDsoProposal)
          )(dummyDomain.create(_)(store.multiDomainAcsStore))
        } yield {
          def cidsAt(t: CantonTimestamp) = store
            .listExpiredWithdrawVestedFundsProposals(None)(t, PageLimit.tryCreate(10))(
              TraceContext.empty
            )
            .futureValue
            .map(_.contract.contractId)

          cidsAt(time(1)) should be(empty)
          // 'contract_expires_at < now' is strict: a proposal is not expired at its own expiresAt.
          cidsAt(time(2)) should be(empty)
          cidsAt(time(3)) should contain theSameElementsAs Seq(dsoProposal.contractId)
          cidsAt(time(5)) should contain theSameElementsAs Seq(
            dsoProposal.contractId,
            laterDsoProposal.contractId,
          )
        }
      }

      unavailablePartiesStores.foreach { case (storeKind, mkUnavailablePartiesStore) =>
        s"respects ignored owners and vesting controllers ($storeKind)" in {
          val owner = userParty(1)
          val provider = userParty(2)
          val vestingController = userParty(3)
          val ownerProposal = withdrawVestedFundsProposal(
            owner,
            Instant.EPOCH,
            NonEmptyList.one(owner),
            time(2).toInstant,
          )
          val faProposal = withdrawVestedFundsProposal(
            userParty(5),
            Instant.EPOCH,
            NonEmptyList.one(userParty(5)),
            time(2).toInstant,
            vestingSpec = vestingLockSpecification(
              new splice.governancelock.governancelockkind.GLK_FeaturedApp(
                provider.toProtoPrimitive
              ),
              time(2).toInstant,
            ).vestingLockSpecificationValue,
          )
          val controlledProposal = withdrawVestedFundsProposal(
            userParty(6),
            Instant.EPOCH,
            NonEmptyList.one(vestingController),
            time(2).toInstant,
            vestingSpec = vestingLockSpecification(
              new splice.governancelock.governancelockkind.GLK_SuperValidatorRightsOwner("sv1"),
              time(2).toInstant,
              vestingControllers = Some(Seq(Seq(userParty(6)), Seq(vestingController))),
            ).vestingLockSpecificationValue,
          )
          val allProposals = Seq(ownerProposal, faProposal, controlledProposal)
          for {
            store <- mkStore()
            _ <- MonadUtil.sequentialTraverse(allProposals)(
              dummyDomain.create(_)(store.multiDomainAcsStore)
            )
          } yield {
            def cidsIgnoring(ignored: Set[PartyId]) = store
              .listExpiredWithdrawVestedFundsProposals(
                Some(mkUnavailablePartiesStore(ignored).futureValue)
              )(time(3), PageLimit.tryCreate(10))(TraceContext.empty)
              .futureValue
              .map(_.contract.contractId)

            cidsIgnoring(Set.empty) should contain theSameElementsAs allProposals.map(_.contractId)
            cidsIgnoring(Set(owner)) should contain theSameElementsAs
              Seq(faProposal.contractId, controlledProposal.contractId)
            cidsIgnoring(Set(vestingController)) should contain theSameElementsAs
              Seq(ownerProposal.contractId, faProposal.contractId)
            cidsIgnoring(Set(provider, dsoParty)) should contain theSameElementsAs
              allProposals.map(_.contractId)
          }
        }
      }

    }

    "contractFilter" should {

      "ingest GovernanceLocks scoped to the DSO party" in {
        val dsoLock = governanceLock(userParty(1), amount = BigDecimal(10))
        val otherDsoLock =
          governanceLock(userParty(2), amount = BigDecimal(20), dso = userParty(4))
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(Seq(dsoLock, otherDsoLock))(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          result <- store.multiDomainAcsStore.listContracts(
            splice.governancelock.GovernanceLock.COMPANION
          )
        } yield {
          result.map(_.contractId) should contain theSameElementsAs Seq(dsoLock.contractId)
        }
      }

      "ingest FeaturedAppUnderlockInstructions scoped to the DSO party" in {
        val underlocked = featuredAppUnderlockInstruction(
          userParty(1),
          underlocked = true,
          expiresAt = time(2).toInstant,
        )
        val recovered = featuredAppUnderlockInstruction(
          userParty(2),
          underlocked = false,
          expiresAt = time(4).toInstant,
        )
        val otherDso = featuredAppUnderlockInstruction(
          userParty(1),
          underlocked = true,
          expiresAt = time(2).toInstant,
          dso = userParty(4),
        )
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(Seq(underlocked, recovered, otherDso))(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          result <- store.multiDomainAcsStore.listContracts(
            splice.dso.instruction.FeaturedAppUnderlockInstruction.COMPANION
          )
        } yield {
          result.map(_.contractId) should contain theSameElementsAs Seq(
            underlocked.contractId,
            recovered.contractId,
          )
          // The ingested expiry lets the expiry automation find the
          // instructions by `contract_expires_at`.
          val listExpired = store.multiDomainAcsStore.listExpiredFromPayloadExpiry(
            splice.dso.instruction.FeaturedAppUnderlockInstruction.COMPANION
          )
          def expiredAt(t: CantonTimestamp) =
            listExpired(t, PageLimit.tryCreate(10))(TraceContext.empty).futureValue
              .map(_.contract.contractId)
          expiredAt(time(2)) should be(empty)
          expiredAt(time(3)) should contain theSameElementsAs Seq(underlocked.contractId)
          expiredAt(time(5)) should contain theSameElementsAs Seq(
            underlocked.contractId,
            recovered.contractId,
          )
        }
      }

    }

    "lookupSvOnboardingConfirmedByParty" should {
      offsetFreeLookupTest(
        create = svOnboardingConfirmed("good", userParty(1), "good-pid"),
        noise = Seq(svOnboardingConfirmed("bad", userParty(2), "bad-pid")),
      )(_.lookupSvOnboardingConfirmedByParty(userParty(1)))
    }
    lookupTests("lookupSvOnboardingConfirmedByNameWithOffset")(
      create = svOnboardingConfirmed("good", userParty(1), "good-pid"),
      noise = Seq(svOnboardingConfirmed("bad", userParty(2), "bad-pid")),
    )(
      _.lookupSvOnboardingConfirmedByNameWithOffset("good")
    )
    val now = Instant.now()
    val timeInThePast = now.truncatedTo(ChronoUnit.MICROS).minusSeconds(3600)
    lookupTests("lookupAnsEntryByNameWithOffset")(
      create = ansEntry(userParty(1), "good"),
      noise = Seq(ansEntry(userParty(2), "bad"), ansEntry(userParty(3), "expired", timeInThePast)),
    )(
      _.lookupAnsEntryByNameWithOffset("good", CantonTimestamp.assertFromInstant(now))
    )
    def paymentId(n: Int) = new SubscriptionInitialPayment.ContractId(validContractId(n))
    def newReferenceId = new SubscriptionRequest.ContractId(nextCid())
    lookupTests("lookupSubscriptionInitialPaymentWithOffset")(
      create = subscriptionInitialPayment(
        newReferenceId,
        paymentId(1),
        userParty(1),
        dsoParty,
        BigDecimal(1.0),
      ),
      noise = Seq(
        subscriptionInitialPayment(
          newReferenceId,
          paymentId(2),
          userParty(2),
          dsoParty,
          BigDecimal(2.0),
        ),
        subscriptionInitialPayment(
          newReferenceId,
          paymentId(3),
          userParty(3),
          dsoParty,
          BigDecimal(3.0),
        ),
      ),
    )(
      _.lookupSubscriptionInitialPaymentWithOffset(paymentId(1))
    )
    lookupTests("lookupFeaturedAppRightWithOffset")(
      create = featuredAppRight(userParty(1)),
      noise = (2 to 4).map(n => featuredAppRight(userParty(n))),
    )(
      _.lookupFeaturedAppRightWithOffset(userParty(1))
    )

    "DedicatedSynchronizer" should {
      def lookup(store: SvDsoStore, cid: DedicatedSynchronizer.ContractId) =
        store.multiDomainAcsStore.lookupContractById(DedicatedSynchronizer.COMPANION)(cid)

      "be found by contract id" in {
        val wanted = registeredSynchronizer(userParty(1), "dedicated::1220aa")
        val other = registeredSynchronizer(userParty(2), "dedicated::1220bb")
        for {
          store <- mkStore()
          _ <- dummyDomain.create(wanted)(store.multiDomainAcsStore)
          _ <- dummyDomain.create(other)(store.multiDomainAcsStore)
          result <- lookup(store, wanted.contractId)
        } yield result.map(_.contract) should be(Some(wanted))
      }

      // An update or archive vote archives the registration it names, which leaves any other
      // vote naming it stale.
      "not be found by contract id once archived" in {
        val registration = registeredSynchronizer(userParty(1), "dedicated::1220aa")
        for {
          store <- mkStore()
          _ <- dummyDomain.create(registration)(store.multiDomainAcsStore)
          _ <- dummyDomain.archive(registration)(store.multiDomainAcsStore)
          result <- lookup(store, registration.contractId)
        } yield result should be(None)
      }

      // The ledger does not prevent two registrations of one synchronizer id, so the SV UI lists
      // them all and rejects a proposal to register an id that has one.
      "list the active registrations of a synchronizer id, in contract-id order" in {
        val lower = registeredSynchronizer(userParty(1), "dedicated::1220aa")
        val higher = registeredSynchronizer(userParty(2), "dedicated::1220aa")
        val archived = registeredSynchronizer(userParty(3), "dedicated::1220aa")
        val other = registeredSynchronizer(userParty(4), "dedicated::1220bb")
        lower.contractId.contractId should be < higher.contractId.contractId
        for {
          store <- mkStore()
          // Ingest `lower` second so insertion order and contract-id order disagree.
          _ <- dummyDomain.create(higher)(store.multiDomainAcsStore)
          _ <- dummyDomain.create(lower)(store.multiDomainAcsStore)
          _ <- dummyDomain.create(archived)(store.multiDomainAcsStore)
          _ <- dummyDomain.archive(archived)(store.multiDomainAcsStore)
          _ <- dummyDomain.create(other)(store.multiDomainAcsStore)
          listed <- store.listSynchronizerRegistrations("dedicated::1220aa")
          missing <- store.listSynchronizerRegistrations("dedicated::1220zz")
        } yield {
          listed.map(_.contract) should be(Seq(lower, higher))
          missing should be(empty)
        }
      }
    }

    "lookupFeaturedAppRightWithOffset with several rights for the provider" should {
      "return the newest one, breaking ties by contract id" in {
        val t1 = Instant.parse("2024-03-01T10:00:00Z")
        val t2 = t1.plusSeconds(1)
        val older = featuredAppRight(userParty(1), validContractId(1)).copy(createdAt = t1)
        val newerHighCid =
          featuredAppRight(userParty(1), validContractId(3)).copy(createdAt = t2)
        val newerLowCid =
          featuredAppRight(userParty(1), validContractId(2)).copy(createdAt = t2)
        val otherProvider =
          featuredAppRight(userParty(2), validContractId(4)).copy(createdAt = t2.plusSeconds(1))
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(Seq(newerHighCid, older, newerLowCid, otherProvider))(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          result <- store.lookupFeaturedAppRightWithOffset(userParty(1))
        } yield result.value.map(_.contract) shouldBe Some(newerLowCid)
      }
    }

    "listFeaturedAppRightsForProvider" should {
      "return the provider's rights newest first, breaking ties by contract id" in {
        val t1 = Instant.parse("2024-03-01T10:00:00Z")
        val t2 = t1.plusSeconds(1)
        val older = featuredAppRight(userParty(1), validContractId(1)).copy(createdAt = t1)
        val newerHighCid =
          featuredAppRight(userParty(1), validContractId(3)).copy(createdAt = t2)
        val newerLowCid =
          featuredAppRight(userParty(1), validContractId(2)).copy(createdAt = t2)
        val otherProvider =
          featuredAppRight(userParty(2), validContractId(4)).copy(createdAt = t2.plusSeconds(1))
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(Seq(newerHighCid, older, newerLowCid, otherProvider))(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          result <- store.listFeaturedAppRightsForProvider(userParty(1), PageLimit.tryCreate(10))
        } yield result.map(_.contract) shouldBe Seq(newerLowCid, newerHighCid, older)
      }
    }

    "listFeaturedAppRightProvidersWithDuplicatesSample" should {
      "return only providers with more than one right" in {
        val rights = Seq(
          featuredAppRight(userParty(1)),
          featuredAppRight(userParty(2)),
          featuredAppRight(userParty(2)),
          featuredAppRight(userParty(3)),
          featuredAppRight(userParty(3)),
          featuredAppRight(userParty(3)),
        )
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(rights)(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          result <- store.listFeaturedAppRightProvidersWithDuplicatesSample(
            PageLimit.tryCreate(10)
          )
        } yield result should contain theSameElementsAs Seq(userParty(2), userParty(3))
      }
    }

    "listOutOfSyncProviderObservedFeaturedAppRightsSample" should {
      "return only rights that don't match the providerShouldObserve param" in {
        val noneRight = featuredAppRight(userParty(1), providerIsObserver = None)
        val trueRight = featuredAppRight(userParty(2), providerIsObserver = Some(true))
        val falseRight = featuredAppRight(userParty(3), providerIsObserver = Some(false))
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(Seq(noneRight, trueRight, falseRight))(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          resultShouldObserve <- store.listOutOfSyncProviderObservedFeaturedAppRightsSample(
            true,
            PageLimit.tryCreate(10),
          )
          resultShouldNotObserve <- store.listOutOfSyncProviderObservedFeaturedAppRightsSample(
            false,
            PageLimit.tryCreate(10),
          )
        } yield {
          resultShouldObserve.map(_.contractId) should contain theSameElementsAs
            Seq(falseRight.contractId)
          resultShouldNotObserve.map(_.contractId) should contain theSameElementsAs
            Seq(noneRight, trueRight).map(_.contractId)
        }
      }
    }

    "findFeaturedAppRightsForParties" should {
      "return empty when the query set is empty" in {
        for {
          store <- mkStore()
          _ <- dummyDomain.create(
            featuredAppRight(providerParty(1), opsParties = ops(userParty(1)))
          )(store.multiDomainAcsStore)
          result <- store.listFeaturedAppRightsForParties(Seq.empty)
        } yield result shouldBe empty
      }

      "return the right whose opsParties overlap the query set" in {
        val cid = nextCid()
        for {
          store <- mkStore()
          _ <- dummyDomain.create(
            featuredAppRight(
              providerParty(1),
              contractId = cid,
              opsParties = ops(userParty(1), userParty(2)),
            )
          )(store.multiDomainAcsStore)
          result <- store.listFeaturedAppRightsForParties(Seq(userParty(2), userParty(3)))
        } yield result.map(_.contractId.contractId).toSet shouldBe Set(cid)
      }

      "return empty when there is no overlap" in {
        for {
          store <- mkStore()
          _ <- dummyDomain.create(
            featuredAppRight(providerParty(1), opsParties = ops(userParty(1)))
          )(store.multiDomainAcsStore)
          result <- store.listFeaturedAppRightsForParties(Seq(userParty(3)))
        } yield result shouldBe empty
      }

      "return every right a party appears on" in {
        val cid1 = nextCid()
        val cid2 = nextCid()
        for {
          store <- mkStore()
          _ <- dummyDomain.create(
            featuredAppRight(providerParty(1), contractId = cid1, opsParties = ops(userParty(1)))
          )(store.multiDomainAcsStore)
          _ <- dummyDomain.create(
            featuredAppRight(providerParty(2), contractId = cid2, opsParties = ops(userParty(1)))
          )(store.multiDomainAcsStore)
          result <- store.listFeaturedAppRightsForParties(Seq(userParty(1)))
        } yield result.map(_.contractId.contractId).toSet shouldBe Set(cid1, cid2)
      }

      "ignore rights with None or empty opsParties" in {
        for {
          store <- mkStore()
          _ <- dummyDomain.create(
            featuredAppRight(providerParty(1), opsParties = None)
          )(store.multiDomainAcsStore)
          _ <- dummyDomain.create(
            featuredAppRight(providerParty(2), opsParties = Some(Seq.empty))
          )(store.multiDomainAcsStore)
          result <- store.listFeaturedAppRightsForParties(Seq(userParty(1)))
        } yield result shouldBe empty
      }

      "return a right whose provider overlaps the query set" in {
        val cid = nextCid()
        for {
          store <- mkStore()
          _ <- dummyDomain.create(
            featuredAppRight(providerParty(1), contractId = cid, opsParties = ops(userParty(1)))
          )(store.multiDomainAcsStore)
          result <- store.listFeaturedAppRightsForParties(Seq(providerParty(1)))
        } yield result.map(_.contractId.contractId).toSet shouldBe Set(cid)
      }
    }

    "validateFeaturedAppRightAction" should {
      def opsList(ps: Seq[PartyId]): Optional[java.util.List[String]] =
        Optional.of(ps.map(_.toProtoPrimitive).asJava)

      def grantAction(provider: PartyId, opsParties: Seq[PartyId]): ARC_DsoRules =
        new ARC_DsoRules(
          new SRARC_GrantFeaturedAppRight(
            new DsoRules_GrantFeaturedAppRight(
              provider.toProtoPrimitive,
              Optional.empty(),
              Optional.empty(),
              opsList(opsParties),
            )
          )
        )

      def config(opsParties: Seq[PartyId]): splice.amulet.FeaturedAppConfig =
        new splice.amulet.FeaturedAppConfig(
          Optional.empty(),
          Optional.empty(),
          opsList(opsParties),
        )

      def amendAction(
          provider: PartyId,
          baseOps: Seq[PartyId],
          newOps: Seq[PartyId],
      ): ARC_DsoRules =
        new ARC_DsoRules(
          new SRARC_CreateFeaturedAppConfigUpdateInstruction(
            new DsoRules_CreateFeaturedAppConfigUpdateInstruction(
              Collections.singletonList(
                new Tuple2(
                  provider.toProtoPrimitive,
                  new splice.amulet.FeaturedAppRight_UpdateConfig(config(baseOps), config(newOps)),
                )
              )
            )
          )
        )

      def updateConfig(
          baseOps: Seq[PartyId],
          newOps: Seq[PartyId],
      ): splice.amulet.FeaturedAppRight_UpdateConfig =
        new splice.amulet.FeaturedAppRight_UpdateConfig(config(baseOps), config(newOps))

      // all entries (primary + additional) go into a single `updates` list.
      def amendActionMulti(
          primary: (PartyId, Seq[PartyId], Seq[PartyId]),
          additional: Seq[(PartyId, Seq[PartyId], Seq[PartyId])],
      ): ARC_DsoRules =
        new ARC_DsoRules(
          new SRARC_CreateFeaturedAppConfigUpdateInstruction(
            new DsoRules_CreateFeaturedAppConfigUpdateInstruction(
              (new Tuple2(primary._1.toProtoPrimitive, updateConfig(primary._2, primary._3)) +:
                additional.map { case (p, b, n) =>
                  new Tuple2(p.toProtoPrimitive, updateConfig(b, n))
                }).asJava
            )
          )
        )

      "reject a grant when the provider already has a right" in {
        val cid = nextCid()
        for {
          store <- mkStore()
          _ <- dummyDomain.create(featuredAppRight(providerParty(1), contractId = cid))(
            store.multiDomainAcsStore
          )
          result <- FeaturedAppRightValidator.validateFeaturedAppRightAction(
            grantAction(providerParty(1), Seq(userParty(1))),
            store,
          )
        } yield result shouldBe Left(s"parties already in use: ${providerParty(1)} (on right $cid)")
      }

      "accept a clean grant with no conflicts" in {
        for {
          store <- mkStore()
          _ <- dummyDomain.create(
            featuredAppRight(providerParty(1), opsParties = ops(userParty(1)))
          )(store.multiDomainAcsStore)
          result <- FeaturedAppRightValidator.validateFeaturedAppRightAction(
            grantAction(providerParty(2), Seq(userParty(5))),
            store,
          )
        } yield result shouldBe Right(())
      }

      "reject a grant whose opsParties are already in use by another right" in {
        val cid = nextCid()
        for {
          store <- mkStore()
          _ <- dummyDomain.create(
            featuredAppRight(providerParty(1), contractId = cid, opsParties = ops(userParty(1)))
          )(store.multiDomainAcsStore)
          result <- FeaturedAppRightValidator.validateFeaturedAppRightAction(
            grantAction(providerParty(2), Seq(userParty(1))),
            store,
          )
        } yield result shouldBe Left(s"parties already in use: ${userParty(1)} (on right $cid)")
      }

      // a proposed opsParty equals another right's provider
      "reject a grant whose opsParty is another right's provider" in {
        val cid = nextCid()
        for {
          store <- mkStore()
          _ <- dummyDomain.create(featuredAppRight(providerParty(1), contractId = cid))(
            store.multiDomainAcsStore
          )
          result <- FeaturedAppRightValidator.validateFeaturedAppRightAction(
            grantAction(providerParty(2), Seq(providerParty(1))),
            store,
          )
        } yield result shouldBe Left(s"parties already in use: ${providerParty(1)} (on right $cid)")
      }

      // the proposed provider equals another right's opsParty
      "reject a grant whose provider is another right's opsParty" in {
        val cid = nextCid()
        for {
          store <- mkStore()
          _ <- dummyDomain.create(
            featuredAppRight(providerParty(1), contractId = cid, opsParties = ops(userParty(1)))
          )(store.multiDomainAcsStore)
          result <- FeaturedAppRightValidator.validateFeaturedAppRightAction(
            grantAction(userParty(1), Seq(userParty(5))),
            store,
          )
        } yield result shouldBe Left(s"parties already in use: ${userParty(1)} (on right $cid)")
      }

      "reject a grant with duplicate opsParties in the request" in {
        for {
          store <- mkStore()
          result <- FeaturedAppRightValidator.validateFeaturedAppRightAction(
            grantAction(providerParty(2), Seq(userParty(1), userParty(1))),
            store,
          )
        } yield result shouldBe Left(
          s"duplicate exist in opsParties, in the config update request for provider: ${providerParty(2)}"
        )
      }

      "reject a grant where the provider is its own opsParty" in {
        for {
          store <- mkStore()
          result <- FeaturedAppRightValidator.validateFeaturedAppRightAction(
            grantAction(providerParty(2), Seq(providerParty(2))),
            store,
          )
        } yield result shouldBe Left(
          s"provider specified in opsParties, in the config update request for provider: ${providerParty(2)}"
        )
      }

      "reject an amend when no right exists for the provider" in {
        for {
          store <- mkStore()
          result <- FeaturedAppRightValidator.validateFeaturedAppRightAction(
            amendAction(providerParty(9), Seq.empty, Seq(userParty(1))),
            store,
          )
        } yield result shouldBe Left(
          s"no FeaturedAppRight found for provider: ${providerParty(9).toProtoPrimitive}"
        )
      }

      "reject an amend whose changed opsParties conflict with another right" in {
        val cid2 = nextCid()
        for {
          store <- mkStore()
          _ <- dummyDomain.create(
            featuredAppRight(providerParty(1), opsParties = ops(userParty(1)))
          )(store.multiDomainAcsStore)
          _ <- dummyDomain.create(
            featuredAppRight(providerParty(2), contractId = cid2, opsParties = ops(userParty(2)))
          )(store.multiDomainAcsStore)
          result <- FeaturedAppRightValidator.validateFeaturedAppRightAction(
            amendAction(providerParty(1), Seq(userParty(1)), Seq(userParty(2))),
            store,
          )
        } yield result shouldBe Left(s"parties already in use: ${userParty(2)} (on right $cid2)")
      }

      "accept an amend that keeps the current opsParties (new == base)" in {
        for {
          store <- mkStore()
          _ <- dummyDomain.create(
            featuredAppRight(providerParty(1), opsParties = ops(userParty(1)))
          )(store.multiDomainAcsStore)
          result <- FeaturedAppRightValidator.validateFeaturedAppRightAction(
            amendAction(providerParty(1), Seq(userParty(1)), Seq(userParty(1))),
            store,
          )
        } yield result shouldBe Right(())
      }

      "reject an amend whose additional updates conflict with another right" in {
        for {
          store <- mkStore()
          _ <- dummyDomain.create(
            featuredAppRight(providerParty(1), opsParties = ops(userParty(1)))
          )(store.multiDomainAcsStore)
          _ <- dummyDomain.create(
            featuredAppRight(providerParty(2), opsParties = ops(userParty(2)))
          )(store.multiDomainAcsStore)
          _ <- dummyDomain.create(
            featuredAppRight(providerParty(3), opsParties = ops(userParty(3)))
          )(store.multiDomainAcsStore)
          // primary (provider1) keeps [u1]; the additional update moves provider2 to [u3],
          // which collides with provider3's existing [u3].
          result <- FeaturedAppRightValidator.validateFeaturedAppRightAction(
            amendActionMulti(
              (providerParty(1), Seq(userParty(1)), Seq(userParty(1))),
              Seq((providerParty(2), Seq(userParty(2)), Seq(userParty(3)))),
            ),
            store,
          )
        } yield result.isLeft shouldBe true
      }

      "accept an amend whose primary and additional updates are all conflict-free" in {
        for {
          store <- mkStore()
          _ <- dummyDomain.create(
            featuredAppRight(providerParty(1), opsParties = ops(userParty(1)))
          )(store.multiDomainAcsStore)
          _ <- dummyDomain.create(
            featuredAppRight(providerParty(2), opsParties = ops(userParty(2)))
          )(store.multiDomainAcsStore)
          result <- FeaturedAppRightValidator.validateFeaturedAppRightAction(
            amendActionMulti(
              (providerParty(1), Seq(userParty(1)), Seq(userParty(1))),
              Seq((providerParty(2), Seq(userParty(2)), Seq(userParty(2)))),
            ),
            store,
          )
        } yield result shouldBe Right(())
      }

      "accept a non-featured-app action" in {
        for {
          store <- mkStore()
          result <- FeaturedAppRightValidator.validateFeaturedAppRightAction(
            removeUserAction,
            store,
          )
        } yield result shouldBe Right(())
      }
    }

    "resolveOps" should {
      "keep the current parties when new == base" in {
        Future.successful(
          FeaturedAppRightValidator.resolveOps(
            baseParties = Seq(userParty(1)),
            currentParties = Seq(userParty(1), userParty(2)),
            proposedParties = Seq(userParty(1)),
          ) shouldBe Seq(userParty(1), userParty(2))
        )
      }

      "use the proposed parties when new != base" in {
        Future.successful(
          FeaturedAppRightValidator.resolveOps(
            baseParties = Seq(userParty(1)),
            currentParties = Seq(userParty(1)),
            proposedParties = Seq(userParty(2)),
          ) shouldBe Seq(userParty(2))
        )
      }

      "treat None and empty as equal, keeping current" in {
        Future.successful(
          FeaturedAppRightValidator.resolveOps(
            baseParties = Seq.empty,
            currentParties = Seq(userParty(1)),
            proposedParties = Seq.empty,
          ) shouldBe Seq(userParty(1))
        )
      }
    }

    "getOpenMiningRoundTriple" should {

      "return the oldest, middle, newest mining rounds" in {
        for {
          store <- mkStore()
          (oldest, middle, newest) <- createMiningRoundsTriple(store)
          result <- store.getOpenMiningRoundTriple()
        } yield result should be(
          MiningRoundsStore.OpenMiningRoundTriple(
            oldest = oldest,
            middle = middle,
            newest = newest,
            dummyDomain,
          )
        )
      }

    }

    "listExpiredAmulets" should {

      "return all the amulets that are expired as of the latest open mining round" in {
        val expiresAtRound2 = amulet(storeSvParty, 1.0, 1, 1.0)
        val expiresAtRound3 = amulet(storeSvParty, 1.0, 2, 1.0)
        val expiresAtRound4 = amulet(storeSvParty, 3.0, 1, 1.0)
        val wontExpireAnyTimeSoon = amulet(storeSvParty, 10.0, 2, 0.0001)
        for {
          store <- mkStore()
          _ <- dummyDomain.create(dsoRules())(store.multiDomainAcsStore)
          _ <- createMiningRoundsTriple(store, startRound = 3L) // oldest is round 3, newest is 5
          _ <- MonadUtil.sequentialTraverse(
            Seq(expiresAtRound2, expiresAtRound3, expiresAtRound4, wontExpireAnyTimeSoon)
          )(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          result <- store.listExpiredAmulets()(
            CantonTimestamp.now(),
            PageLimit.tryCreate(100),
          )(
            traceContext
          )
        } yield {
          val contracts = result.map(_.contract)
          contracts should contain theSameElementsAs Seq(expiresAtRound2, expiresAtRound3)
        }
      }

      "do not return expired amulets from other domains" in {
        val expiresAtRound2 = amulet(storeSvParty, 1.0, 1, 1.0)
        val expiresAtRound3 = amulet(storeSvParty, 1.0, 2, 1.0)
        for {
          store <- mkStore()
          _ <- dummyDomain.create(dsoRules())(store.multiDomainAcsStore)
          _ <- createMiningRoundsTriple(store, startRound = 3L) // oldest is round 3, newest is 5
          _ <- dummy2Domain.create(expiresAtRound2)(store.multiDomainAcsStore)
          _ <- dummyDomain.create(expiresAtRound3)(store.multiDomainAcsStore)
          result <- store.listExpiredAmulets()(
            CantonTimestamp.now(),
            PageLimit.tryCreate(100),
          )(
            traceContext
          )
        } yield {
          val contracts = result.map(_.contract)
          contracts should contain theSameElementsAs Seq(expiresAtRound3)
        }
      }

      "respects ignored parties" in {
        val party1 = userParty(1)
        val party2 = userParty(2)
        val party3 = userParty(3)
        val expiresAtRound2 = amulet(party1, 1.0, 1, 1.0)
        val expiresAtRound3 = amulet(party2, 1.0, 2, 1.0)
        val expiresAtRound4 = amulet(party3, 3.0, 1, 1.0)
        val wontExpireAnyTimeSoon = amulet(party1, 10.0, 2, 0.0001)
        for {
          store <- mkStore()
          _ <- dummyDomain.create(dsoRules())(store.multiDomainAcsStore)
          _ <- createMiningRoundsTriple(store, startRound = 4L) // oldest is round 4, newest is 6
          _ <- MonadUtil.sequentialTraverse(
            Seq(expiresAtRound2, expiresAtRound3, expiresAtRound4, wontExpireAnyTimeSoon)
          )(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          result <- store.listExpiredAmulets()(
            CantonTimestamp.now(),
            PageLimit.tryCreate(100),
          )(
            traceContext
          )
          resultNoParty1 <- store.listExpiredAmulets(
            Some(new InMemoryUnavailablePartiesStore(Set(party1)))
          )(
            CantonTimestamp.now(),
            PageLimit.tryCreate(100),
          )(
            traceContext
          )
          resultNoParty2 <- store.listExpiredAmulets(
            Some(new InMemoryUnavailablePartiesStore(Set(party2)))
          )(
            CantonTimestamp.now(),
            PageLimit.tryCreate(100),
          )(
            traceContext
          )
          resultNoParty1And2 <- store.listExpiredAmulets(
            Some(new InMemoryUnavailablePartiesStore(Set(party1, party2)))
          )(
            CantonTimestamp.now(),
            PageLimit.tryCreate(100),
          )(
            traceContext
          )
        } yield {
          result.map(_.contract) should contain theSameElementsAs Seq(
            expiresAtRound2,
            expiresAtRound3,
            expiresAtRound4,
          )
          resultNoParty1.map(_.contract) should contain theSameElementsAs Seq(
            expiresAtRound3,
            expiresAtRound4,
          )
          resultNoParty2.map(_.contract) should contain theSameElementsAs Seq(
            expiresAtRound2,
            expiresAtRound4,
          )
          resultNoParty1And2.map(_.contract) should contain theSameElementsAs Seq(expiresAtRound4)
        }
      }

      "correctly ignore parties added after referencing the party ignore store" in {
        val party1 = userParty(1)
        val party2 = userParty(2)
        val party3 = userParty(3)
        val expiresAtRound3 = amulet(party2, 1.0, 2, 1.0)
        val expiresAtRound4 = amulet(party3, 3.0, 1, 1.0)
        val partiesToIgnore = new InMemoryUnavailablePartiesStore(Set(party1))
        val wontExpireAnyTimeSoon = amulet(party1, 10.0, 2, 0.0001)
        for {
          store <- mkStore()
          _ <- dummyDomain.create(dsoRules())(store.multiDomainAcsStore)
          _ <- createMiningRoundsTriple(store, startRound = 4L) // oldest is round 4, newest is 6
          _ <- MonadUtil.sequentialTraverse(
            Seq(expiresAtRound3, expiresAtRound4, wontExpireAnyTimeSoon)
          )(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          expiredAmuletFunction = store.listExpiredAmulets(Some(partiesToIgnore))
          result_beforeAdd <- expiredAmuletFunction(
            CantonTimestamp.now(),
            PageLimit.tryCreate(100),
          )(
            traceContext
          )
          _ <- partiesToIgnore.addParties(Seq(party2))
          result_afterAdd <- expiredAmuletFunction(
            CantonTimestamp.now(),
            PageLimit.tryCreate(100),
          )(
            traceContext
          )
        } yield {
          result_beforeAdd.map(_.contract) should contain theSameElementsAs Seq(
            expiresAtRound3,
            expiresAtRound4,
          )
          result_afterAdd.map(_.contract) should contain theSameElementsAs Seq(
            expiresAtRound4
          )
        }
      }

    }

    "listLockedExpiredAmulets" should {

      "return all the locked amulets that are expired as of the latest open mining round" in {
        val expiresAtRound2 = lockedAmulet(storeSvParty, 1.0, 1, 1.0)
        val expiresAtRound3 = lockedAmulet(storeSvParty, 1.0, 2, 1.0)
        val expiresAtRound4 = lockedAmulet(storeSvParty, 3.0, 1, 1.0)
        val wontExpireAnyTimeSoon = lockedAmulet(storeSvParty, 10.0, 2, 0.0001)
        for {
          store <- mkStore()
          _ <- dummyDomain.create(dsoRules())(store.multiDomainAcsStore)
          _ <- createMiningRoundsTriple(store, startRound = 3L) // oldest is round 3, newest is 5
          _ <- MonadUtil.sequentialTraverse(
            Seq(expiresAtRound2, expiresAtRound3, expiresAtRound4, wontExpireAnyTimeSoon)
          )(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          result <- store.listLockedExpiredAmulets()(
            CantonTimestamp.now(),
            PageLimit.tryCreate(100),
          )(
            traceContext
          )
        } yield {
          val contracts = result.map(_.contract)
          contracts should contain theSameElementsAs Seq(expiresAtRound2, expiresAtRound3)
        }
      }

      "do not return expired locked amulets from other domains" in {
        val expiresAtRound2 = lockedAmulet(storeSvParty, 1.0, 1, 1.0)
        val expiresAtRound3 = lockedAmulet(storeSvParty, 1.0, 2, 1.0)
        for {
          store <- mkStore()
          _ <- dummyDomain.create(dsoRules())(store.multiDomainAcsStore)
          _ <- createMiningRoundsTriple(store, startRound = 3L) // oldest is round 3, newest is 5
          _ <- dummy2Domain.create(expiresAtRound2)(store.multiDomainAcsStore)
          _ <- dummyDomain.create(expiresAtRound3)(store.multiDomainAcsStore)
          result <- store.listLockedExpiredAmulets()(
            CantonTimestamp.now(),
            PageLimit.tryCreate(100),
          )(
            traceContext
          )
        } yield {
          val contracts = result.map(_.contract)
          contracts should contain theSameElementsAs Seq(expiresAtRound3)
        }
      }

      "respects ignored parties" in {
        val party1 = userParty(1)
        val party2 = userParty(2)
        val party3 = userParty(3)
        val expiresAtRound2 = lockedAmulet(party1, 1.0, 1, 1.0, holders = Seq(party1))
        val expiresAtRound3 = lockedAmulet(party2, 1.0, 2, 1.0, holders = Seq(party2, party3))
        val expiresAtRound4 = lockedAmulet(party3, 3.0, 1, 1.0, holders = Seq.empty)
        val wontExpireAnyTimeSoon = lockedAmulet(party1, 10.0, 2, 0.0001, holders = Seq(party1))
        for {
          store <- mkStore()
          _ <- dummyDomain.create(dsoRules())(store.multiDomainAcsStore)
          _ <- createMiningRoundsTriple(store, startRound = 4L) // oldest is round 4, newest is 6
          _ <- MonadUtil.sequentialTraverse(
            Seq(expiresAtRound2, expiresAtRound3, expiresAtRound4, wontExpireAnyTimeSoon)
          )(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          result <- store.listLockedExpiredAmulets()(
            CantonTimestamp.now(),
            PageLimit.tryCreate(100),
          )(
            traceContext
          )
          resultNoParty1 <- store.listLockedExpiredAmulets(
            Some(new InMemoryUnavailablePartiesStore(Set(party1)))
          )(
            CantonTimestamp.now(),
            PageLimit.tryCreate(100),
          )(
            traceContext
          )
          resultNoParty2 <- store.listLockedExpiredAmulets(
            Some(new InMemoryUnavailablePartiesStore(Set(party2)))
          )(
            CantonTimestamp.now(),
            PageLimit.tryCreate(100),
          )(
            traceContext
          )
          resultNoParty1And2 <- store.listLockedExpiredAmulets(
            Some(new InMemoryUnavailablePartiesStore(Set(party1, party2)))
          )(
            CantonTimestamp.now(),
            PageLimit.tryCreate(100),
          )(
            traceContext
          )
          resultNoParty3 <- store.listLockedExpiredAmulets(
            Some(new InMemoryUnavailablePartiesStore(Set(party3)))
          )(
            CantonTimestamp.now(),
            PageLimit.tryCreate(100),
          )(
            traceContext
          )
        } yield {
          result.map(_.contract) should contain theSameElementsAs Seq(
            expiresAtRound2,
            expiresAtRound3,
            expiresAtRound4,
          )
          resultNoParty1.map(_.contract) should contain theSameElementsAs Seq(
            expiresAtRound3,
            expiresAtRound4,
          )
          resultNoParty2.map(_.contract) should contain theSameElementsAs Seq(
            expiresAtRound2,
            expiresAtRound4,
          )
          resultNoParty3.map(_.contract) should contain theSameElementsAs Seq(expiresAtRound2)
          resultNoParty1And2.map(_.contract) should contain theSameElementsAs Seq(expiresAtRound4)
        }
      }

      "correctly ignore parties added after referencing the party ignore store" in {
        val party1 = userParty(1)
        val party2 = userParty(2)
        val party3 = userParty(3)
        val expiresAtRound3 = lockedAmulet(party2, 1.0, 2, 1.0, holders = Seq(party2, party3))
        val expiresAtRound4 = lockedAmulet(party3, 3.0, 1, 1.0, holders = Seq.empty)
        val partiesToIgnore = new InMemoryUnavailablePartiesStore(Set(party1))
        val wontExpireAnyTimeSoon = lockedAmulet(party1, 10.0, 2, 0.0001, holders = Seq(party1))
        for {
          store <- mkStore()
          _ <- dummyDomain.create(dsoRules())(store.multiDomainAcsStore)
          _ <- createMiningRoundsTriple(store, startRound = 4L) // oldest is round 4, newest is 6
          _ <- MonadUtil.sequentialTraverse(
            Seq(expiresAtRound3, expiresAtRound4, wontExpireAnyTimeSoon)
          )(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          expiredLockedAmuletFunction = store.listLockedExpiredAmulets(Some(partiesToIgnore))
          result_beforeAdd <- expiredLockedAmuletFunction(
            CantonTimestamp.now(),
            PageLimit.tryCreate(100),
          )(
            traceContext
          )
          _ <- partiesToIgnore.addParties(Seq(party2))
          result_afterAdd <- expiredLockedAmuletFunction(
            CantonTimestamp.now(),
            PageLimit.tryCreate(100),
          )(
            traceContext
          )
        } yield {
          result_beforeAdd.map(_.contract) should contain theSameElementsAs Seq(
            expiresAtRound3,
            expiresAtRound4,
          )
          result_afterAdd.map(_.contract) should contain theSameElementsAs Seq(
            expiresAtRound4
          )
        }
      }
    }

    "listExpiredAmuletAllocations" should {

      "return expired allocations and respect ignored parties" in {
        val now = Instant.parse("2025-01-01T12:00:00.000000Z")
        val past = now.minusSeconds(3600)
        val future = now.plusSeconds(3600)
        val amount = new java.math.BigDecimal("10.0").setScale(10)

        val expiredCid = amuletAllocation(
          sender = userParty(1),
          receiver = userParty(3),
          executor = userParty(4),
          amount = amount,
          requestedAt = past.minusSeconds(3600),
          allocateBefore = past.minusSeconds(1800),
          settleBefore = past,
        )

        val activeCid = amuletAllocation(
          sender = userParty(1),
          receiver = userParty(2),
          executor = userParty(4),
          amount = amount,
          requestedAt = now,
          allocateBefore = now.plusSeconds(1800),
          settleBefore = future,
        )

        val ignoredCid = amuletAllocation(
          sender = userParty(2),
          receiver = userParty(1),
          executor = userParty(4),
          amount = amount,
          requestedAt = past.minusSeconds(3600),
          allocateBefore = past.minusSeconds(1800),
          settleBefore = past,
        )

        for {
          store <- mkStore()
          _ <- dummyDomain.create(dsoRules())(store.multiDomainAcsStore)
          _ <- MonadUtil.sequentialTraverse(Seq(expiredCid, activeCid, ignoredCid))(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )

          resultAll <- store.listExpiredAmuletAllocations()(
            CantonTimestamp.assertFromInstant(now),
            PageLimit.tryCreate(100),
          )(traceContext)

          resultFiltered <- store.listExpiredAmuletAllocations(
            Some(new InMemoryUnavailablePartiesStore(Set(userParty(2))))
          )(
            CantonTimestamp.assertFromInstant(now),
            PageLimit.tryCreate(100),
          )(traceContext)

          resultFilteredTwoParties <- store.listExpiredAmuletAllocations(
            Some(new InMemoryUnavailablePartiesStore(Set(userParty(2), userParty(3))))
          )(
            CantonTimestamp.assertFromInstant(now),
            PageLimit.tryCreate(100),
          )(traceContext)

        } yield {
          val allContracts = resultAll.map(_.contract)
          allContracts should contain(expiredCid)
          allContracts should contain(ignoredCid)
          allContracts should not contain activeCid

          val filteredContracts = resultFiltered.map(_.contract)
          filteredContracts should contain(expiredCid)
          filteredContracts should not contain ignoredCid
          filteredContracts should not contain activeCid

          val filteredTwoPartiesContracts = resultFilteredTwoParties.map(_.contract)
          filteredTwoPartiesContracts should not contain expiredCid
          filteredTwoPartiesContracts should not contain ignoredCid
          filteredTwoPartiesContracts should not contain activeCid
        }
      }
    }

    "listExpiredAmuletAllocationsV2" should {

      "filter ignored parties by both allocation owner and settlement executors" in {
        val now = Instant.parse("2025-01-01T12:00:00.000000Z")
        val past = now.minusSeconds(3600)
        val amount = new java.math.BigDecimal("10.0").setScale(10)

        def amuletAllocationV2(
            authorizer: PartyId,
            receiver: PartyId,
            executors: Seq[PartyId],
            amount: java.math.BigDecimal,
            expiresAt: Instant,
            createdAt: Instant,
            contractId: String = nextCid(),
        ): Contract[
          splice.amuletallocationv2.AmuletAllocationV2.ContractId,
          splice.amuletallocationv2.AmuletAllocationV2,
        ] = {
          def account(owner: PartyId) =
            new holdingv2.Account(Optional.of(owner.toProtoPrimitive), Optional.empty(), "")

          val emptyMetadata = new Metadata(Collections.emptyMap())
          val template = new splice.amuletallocationv2.AmuletAllocationV2(
            Optional.empty(),
            new allocationv2.SettlementInfo(
              executors.map(_.toProtoPrimitive).asJava,
              "test-settlement",
              Optional.empty(),
              emptyMetadata,
            ),
            new allocationv2.AllocationSpecification(
              dsoParty.toProtoPrimitive,
              account(authorizer),
              java.util.List.of(
                new allocationv2.TransferLegSide(
                  "leg-1",
                  allocationv2.TransferSide.SENDERSIDE,
                  account(receiver),
                  amount,
                  "Amulet",
                  emptyMetadata,
                )
              ),
              Optional.of(expiresAt),
              Optional.empty[java.util.Map[String, java.math.BigDecimal]](),
              false,
              emptyMetadata,
            ),
            expiresAt,
            0L,
            createdAt,
          )

          contract(
            splice.amuletallocationv2.AmuletAllocationV2.TEMPLATE_ID_WITH_PACKAGE_ID,
            new splice.amuletallocationv2.AmuletAllocationV2.ContractId(contractId),
            template,
          )
        }

        val authorizerToIgnore = userParty(2)
        val executorToIgnore1 = userParty(3)
        val executorToIgnore2 = userParty(7)

        val ownerIgnoredCid = amuletAllocationV2(
          authorizer = authorizerToIgnore,
          receiver = userParty(5),
          executors = Seq(userParty(6)),
          amount = amount,
          expiresAt = past,
          createdAt = past.minusSeconds(3600),
        )

        val executorIgnored1Cid = amuletAllocationV2(
          authorizer = userParty(1),
          receiver = userParty(5),
          executors = Seq(executorToIgnore1, userParty(6)),
          amount = amount,
          expiresAt = past,
          createdAt = past.minusSeconds(3600),
        )

        val executorIgnored2Cid = amuletAllocationV2(
          authorizer = userParty(1),
          receiver = userParty(5),
          executors = Seq(executorToIgnore2, userParty(6)),
          amount = amount,
          expiresAt = past,
          createdAt = past.minusSeconds(3600),
        )

        val visibleCid = amuletAllocationV2(
          authorizer = userParty(1),
          receiver = userParty(4),
          executors = Seq(userParty(6)),
          amount = amount,
          expiresAt = past,
          createdAt = past.minusSeconds(3600),
        )

        for {
          store <- mkStore()
          _ <- dummyDomain.create(dsoRules())(store.multiDomainAcsStore)
          _ <- MonadUtil.sequentialTraverse(
            Seq(ownerIgnoredCid, executorIgnored1Cid, executorIgnored2Cid, visibleCid)
          )(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )

          resultAll <- store.listExpiredAmuletAllocationsV2(None)(
            CantonTimestamp.assertFromInstant(now),
            PageLimit.tryCreate(100),
          )(traceContext)

          resultOwnerFiltered <- store.listExpiredAmuletAllocationsV2(
            Some(new InMemoryUnavailablePartiesStore(Set(authorizerToIgnore)))
          )(
            CantonTimestamp.assertFromInstant(now),
            PageLimit.tryCreate(100),
          )(traceContext)

          resultExecutorFiltered <- store.listExpiredAmuletAllocationsV2(
            Some(new InMemoryUnavailablePartiesStore(Set(executorToIgnore1)))
          )(
            CantonTimestamp.assertFromInstant(now),
            PageLimit.tryCreate(100),
          )(traceContext)

          resultFullyFiltered <- store.listExpiredAmuletAllocationsV2(
            Some(
              new InMemoryUnavailablePartiesStore(
                Set(authorizerToIgnore, executorToIgnore1, executorToIgnore2)
              )
            )
          )(
            CantonTimestamp.assertFromInstant(now),
            PageLimit.tryCreate(100),
          )(traceContext)

        } yield {
          resultAll.map(_.contract) should contain theSameElementsAs Seq(
            ownerIgnoredCid,
            executorIgnored1Cid,
            executorIgnored2Cid,
            visibleCid,
          )

          resultOwnerFiltered.map(_.contract) should contain theSameElementsAs Seq(
            executorIgnored1Cid,
            executorIgnored2Cid,
            visibleCid,
          )

          resultExecutorFiltered.map(_.contract) should contain theSameElementsAs Seq(
            ownerIgnoredCid,
            executorIgnored2Cid,
            visibleCid,
          )

          resultFullyFiltered.map(_.contract) should contain theSameElementsAs Seq(visibleCid)
        }
      }
    }

    "listExpiredAmuletTransferInstructions" should {

      "return expired instructions and respect ignored parties" in {
        val now = Instant.parse("2025-01-01T12:00:00.000000Z")
        val past = now.minusSeconds(3600)
        val future = now.plusSeconds(3600)
        val amount = new java.math.BigDecimal("10.0").setScale(10)

        val expiredCid = amuletTransferInstruction(
          sender = userParty(1),
          receiver = userParty(3),
          amount = amount,
          requestedAt = past.minusSeconds(60),
          expiresAt = past,
        )

        val activeCid = amuletTransferInstruction(
          sender = userParty(1),
          receiver = userParty(2),
          amount = amount,
          requestedAt = now,
          expiresAt = future,
        )

        val ignoredCid = amuletTransferInstruction(
          sender = userParty(2),
          receiver = userParty(1),
          amount = amount,
          requestedAt = past.minusSeconds(60),
          expiresAt = past,
        )

        for {
          store <- mkStore()
          _ <- dummyDomain.create(dsoRules())(store.multiDomainAcsStore)
          _ <- MonadUtil.sequentialTraverse(Seq(expiredCid, activeCid, ignoredCid))(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )

          resultAll <- store.listExpiredAmuletTransferInstructions()(
            CantonTimestamp.assertFromInstant(now),
            PageLimit.tryCreate(100),
          )(traceContext)

          resultFiltered <- store.listExpiredAmuletTransferInstructions(
            Some(new InMemoryUnavailablePartiesStore(Set(userParty(2))))
          )(
            CantonTimestamp.assertFromInstant(now),
            PageLimit.tryCreate(100),
          )(traceContext)

        } yield {
          val allContracts = resultAll.map(_.contract)
          allContracts should contain(expiredCid)
          allContracts should contain(ignoredCid)
          allContracts should not contain activeCid

          val filteredContracts = resultFiltered.map(_.contract)
          filteredContracts should contain(expiredCid)
          filteredContracts should not contain ignoredCid
          filteredContracts should not contain activeCid
        }
      }
    }

    "listExpiredRewardCouponsV2" should {

      "return expired observer coupons respecting ignored parties, and always include hidden coupons" in {
        val now = Instant.parse("2025-01-01T12:00:00.000000Z")
        val past = now.minusSeconds(3600)
        val future = now.plusSeconds(3600)

        val expiredHavingBeneficiary = rewardCouponV2(
          round = 1,
          provider = userParty(1),
          beneficiary = Some(userParty(2)),
          expiresAt = past,
        )

        val active = rewardCouponV2(
          round = 1,
          provider = userParty(1),
          beneficiary = Some(userParty(2)),
          expiresAt = future,
        )

        val expiredNoBeneficiary = rewardCouponV2(
          round = 1,
          provider = userParty(3),
          beneficiary = None,
          expiresAt = past,
        )

        val expiredHidden = rewardCouponV2(
          round = 1,
          provider = userParty(4),
          beneficiary = None,
          expiresAt = past,
          providerIsObserver = false,
        )

        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(
            Seq(expiredHavingBeneficiary, active, expiredNoBeneficiary, expiredHidden)
          )(dummyDomain.create(_)(store.multiDomainAcsStore))

          resultAll <- store.listExpiredRewardCouponsV2()(
            CantonTimestamp.assertFromInstant(now),
            PageLimit.tryCreate(100),
          )(traceContext)

          ignoreProvider <- store.listExpiredRewardCouponsV2(
            Some(new InMemoryUnavailablePartiesStore(Set(userParty(1))))
          )(
            CantonTimestamp.assertFromInstant(now),
            PageLimit.tryCreate(100),
          )(traceContext)

          ignoreBeneficiary <- store.listExpiredRewardCouponsV2(
            Some(new InMemoryUnavailablePartiesStore(Set(userParty(2))))
          )(
            CantonTimestamp.assertFromInstant(now),
            PageLimit.tryCreate(100),
          )(traceContext)

          ignoreProviderOfHiddenAndNoBeneficiary <- store.listExpiredRewardCouponsV2(
            Some(new InMemoryUnavailablePartiesStore(Set(userParty(3), userParty(4))))
          )(
            CantonTimestamp.assertFromInstant(now),
            PageLimit.tryCreate(100),
          )(traceContext)
        } yield {
          val all = resultAll.map(_.contract)
          all should contain(expiredHavingBeneficiary)
          all should contain(expiredNoBeneficiary)
          all should contain(expiredHidden)
          all should not contain active

          val byProvider = ignoreProvider.map(_.contract)
          byProvider should not contain expiredHavingBeneficiary
          byProvider should contain(expiredNoBeneficiary)
          byProvider should contain(expiredHidden)

          val byBeneficiary = ignoreBeneficiary.map(_.contract)
          byBeneficiary should not contain expiredHavingBeneficiary
          byBeneficiary should contain(expiredNoBeneficiary)
          byBeneficiary should contain(expiredHidden)

          // expiredHidden coupon is always returned
          val byProviderOfHiddenAndNoBeneficiary =
            ignoreProviderOfHiddenAndNoBeneficiary.map(_.contract)
          byProviderOfHiddenAndNoBeneficiary should contain(expiredHavingBeneficiary)
          byProviderOfHiddenAndNoBeneficiary should not contain expiredNoBeneficiary
          byProviderOfHiddenAndNoBeneficiary should contain(expiredHidden)
        }
      }
    }

    "listTopNonObserverRewardCouponV2Providers" should {

      "return providers by descending hidden-coupon count, excluding observer coupons" in {
        val hidden =
          Seq.fill(3)(userParty(1)) ++ Seq.fill(2)(userParty(2)) ++ Seq(userParty(3))
        val coupons =
          hidden.map(p => rewardCouponV2(round = 1, provider = p, providerIsObserver = false)) ++
            Seq(
              rewardCouponV2(round = 1, provider = userParty(1), providerIsObserver = true),
              rewardCouponV2(round = 1, provider = userParty(4), providerIsObserver = true),
            )
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(coupons)(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          all <- store.listTopNonObserverRewardCouponV2Providers(
            couponScanLimit = 10000,
            maxProviders = 10,
          )
          topTwo <- store.listTopNonObserverRewardCouponV2Providers(
            couponScanLimit = 10000,
            maxProviders = 2,
          )
          scanCapped <- store.listTopNonObserverRewardCouponV2Providers(
            couponScanLimit = 1,
            maxProviders = 10,
          )
        } yield {
          // Ordered by descending count
          all shouldBe Seq(userParty(1) -> 3L, userParty(2) -> 2L, userParty(3) -> 1L)
          topTwo shouldBe Seq(userParty(1) -> 3L, userParty(2) -> 2L)
          scanCapped.map(_._2).sum shouldBe 1L
        }
      }
    }

    "listConfirmations" should {

      "list all confirmations with a matching action" in {
        val goodAction = addUser666Action
        val badActionSameType = addUser667Action
        val badActionDifferentType = removeUserAction
        val goodConfirmations = (1 to 3).map(n => confirmation(n, goodAction))
        val badConfirmation1 = confirmation(4, badActionSameType)
        val badConfirmation2 = confirmation(5, badActionDifferentType)
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(
            goodConfirmations :+ badConfirmation1 :+ badConfirmation2
          )(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          result <- store.listConfirmations(goodAction)
        } yield {
          result should contain theSameElementsAs goodConfirmations
        }
      }

    }

    "list & sum AppRewardCouponsOnDomain" should {

      "list all the app reward coupons on the domain" in {
        val inRound =
          (1 to 3).map(n =>
            appRewardCoupon(round = 3, userParty(n), amount = numeric(n), featured = n % 2 == 0)
          )
        val outOfRound = (1 to 3).map(n => appRewardCoupon(round = 2, userParty(n)))
        val inRoundOtherDomain = (1 to 3).map(n => appRewardCoupon(round = 3, userParty(n)))
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(inRound ++ outOfRound)(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          _ <- MonadUtil.sequentialTraverse(inRoundOtherDomain)(
            dummy2Domain.create(_)(store.multiDomainAcsStore)
          )
          result <- store.listAppRewardCouponsOnDomain(
            round = 3,
            dummyDomain,
            PageLimit.tryCreate(Limit.DefaultMaxPageSize),
          )
          sumResult <- store.sumAppRewardCouponsOnDomain(round = 3, dummyDomain)
        } yield {
          result should contain theSameElementsAs inRound
          sumResult.featured should be(
            inRound.filter(_.payload.featured).map(_.payload.amount).map(BigDecimal(_)).sum
          )
          sumResult.unfeatured should be(
            inRound.filter(!_.payload.featured).map(_.payload.amount).map(BigDecimal(_)).sum
          )
        }
      }

    }

    "list & sum ValidatorRewardCouponsOnDomain" should {

      "list all the validator reward coupons on the domain" in {
        val inRound =
          (1 to 3).map(n => validatorRewardCoupon(round = 3, userParty(n), amount = numeric(n)))
        val outOfRound = (1 to 3).map(n => validatorRewardCoupon(round = 2, userParty(n)))
        val inRoundOtherDomain = (1 to 3).map(n => validatorRewardCoupon(round = 3, userParty(n)))
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(inRound ++ outOfRound)(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          _ <- MonadUtil.sequentialTraverse(inRoundOtherDomain)(
            dummy2Domain.create(_)(store.multiDomainAcsStore)
          )
          result <- store.listValidatorRewardCouponsOnDomain(
            round = 3,
            dummyDomain,
            PageLimit.tryCreate(Limit.DefaultMaxPageSize),
          )
          sumResult <- store.sumValidatorRewardCouponsOnDomain(
            round = 3,
            dummyDomain,
          )
        } yield {
          result should contain theSameElementsAs inRound
          sumResult should be(inRound.map(_.payload.amount).map(BigDecimal(_)).sum)
        }
      }

    }

    "list & sum ValidatorFaucetCouponsOnDomain" should {

      "list all the validator faucet coupons on the domain" in {
        val inRound = (1 to 5).map(n => validatorFaucetCoupon(userParty(n), round = 3))
        val outOfRound = (1 to 3).map(n => validatorFaucetCoupon(userParty(n), round = 2))
        val inRoundOtherDomain = (1 to 3).map(n => validatorFaucetCoupon(userParty(n), round = 3))
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(inRound ++ outOfRound)(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          _ <- MonadUtil.sequentialTraverse(inRoundOtherDomain)(
            dummy2Domain.create(_)(store.multiDomainAcsStore)
          )
          result <- store.listValidatorFaucetCouponsOnDomain(
            round = 3,
            dummyDomain,
            PageLimit.tryCreate(Limit.DefaultMaxPageSize),
          )
          countResult <- store.countValidatorFaucetCouponsOnDomain(
            round = 3,
            dummyDomain,
          )
        } yield {
          result should contain theSameElementsAs inRound
          countResult should be(inRound.size.toLong)
        }
      }

    }

    "list & sum ValidatorLivenessActivityRecordsOnDomain" should {

      "list all the validator liveness activity records on the domain" in {
        val inRound = (1 to 5).map(n => validatorLivenessActivityRecord(userParty(n), round = 3))
        val outOfRound = (1 to 3).map(n => validatorLivenessActivityRecord(userParty(n), round = 2))
        val inRoundOtherDomain =
          (1 to 3).map(n => validatorLivenessActivityRecord(userParty(n), round = 3))
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(inRound ++ outOfRound)(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          _ <- MonadUtil.sequentialTraverse(inRoundOtherDomain)(
            dummy2Domain.create(_)(store.multiDomainAcsStore)
          )
          result <- store.listValidatorLivenessActivityRecordsOnDomain(
            round = 3,
            dummyDomain,
            PageLimit.tryCreate(Limit.DefaultMaxPageSize),
          )
          countResult <- store.countValidatorLivenessActivityRecordsOnDomain(
            round = 3,
            dummyDomain,
          )
        } yield {
          result should contain theSameElementsAs inRound
          countResult should be(inRound.size.toLong)
        }
      }

    }

    "listAppRewardCouponsGroupedByRound" should {

      "return all app reward coupons in a round grouped by round" in {
        val provider1InRound = (1 to 3).map(_ => appRewardCoupon(round = 3, userParty(1)))
        val provider2InRound = (1 to 3).map(_ => appRewardCoupon(round = 3, userParty(2)))
        val provider1OutOfRound = (1 to 3).map(_ => appRewardCoupon(round = 2, userParty(1)))
        val provider2OutOfRound = (1 to 3).map(_ => appRewardCoupon(round = 2, userParty(2)))
        val provider1OtherDomain = (1 to 3).map(_ => appRewardCoupon(round = 3, userParty(1)))
        val provider2OtherDomain = (1 to 3).map(_ => appRewardCoupon(round = 3, userParty(2)))
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(
            provider1InRound ++ provider2InRound ++ provider1OutOfRound ++ provider2OutOfRound
          )(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          _ <- MonadUtil.sequentialTraverse(
            provider1OtherDomain ++ provider2OtherDomain
          )(
            dummy2Domain.create(_)(store.multiDomainAcsStore)
          )
          result <- store.listAppRewardCouponsGroupedByRound(
            domain = dummyDomain,
            batchSize = PageLimit.tryCreate(1000),
            numBatches = PageLimit.tryCreate(1000),
            unavailablePartiesStore = None,
          )
        } yield {
          result should have size 2
          forExactly(1, result) { case RoundBatch(round, cs) =>
            round shouldBe 3
            cs.map(_.contractId)
              .toSet shouldBe provider1InRound.map(_.contractId).toSet ++ provider2InRound
              .map(_.contractId)
              .toSet
          }
          forExactly(1, result) { case RoundBatch(round, cs) =>
            round shouldBe 2
            cs.map(_.contractId)
              .toSet shouldBe provider2OutOfRound.map(_.contractId).toSet ++ provider1OutOfRound
              .map(_.contractId)
              .toSet
          }
        }
      }

    }

    "listValidatorRewardCouponsGroupedByRound" should {

      "return all validator reward coupons in a round grouped by round" in {
        val provider1InRound = (1 to 3).map(_ => validatorRewardCoupon(round = 3, userParty(1)))
        val provider2InRound = (1 to 3).map(_ => validatorRewardCoupon(round = 3, userParty(2)))
        val provider1OutOfRound = (1 to 3).map(_ => validatorRewardCoupon(round = 2, userParty(1)))
        val provider2OutOfRound = (1 to 3).map(_ => validatorRewardCoupon(round = 2, userParty(2)))
        val provider1OtherDomain = (1 to 3).map(_ => validatorRewardCoupon(round = 3, userParty(1)))
        val provider2OtherDomain = (1 to 3).map(_ => validatorRewardCoupon(round = 3, userParty(2)))
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(
            provider1InRound ++ provider2InRound ++ provider1OutOfRound ++ provider2OutOfRound
          )(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          _ <- MonadUtil.sequentialTraverse(
            provider1OtherDomain ++ provider2OtherDomain
          )(
            dummy2Domain.create(_)(store.multiDomainAcsStore)
          )
          result <- store.listValidatorRewardCouponsGroupedByRound(
            domain = dummyDomain,
            batchSize = PageLimit.tryCreate(1000),
            numBatches = PageLimit.tryCreate(1000),
            unavailablePartiesStore = None,
          )
        } yield {
          result should have size 2
          forExactly(1, result) { case RoundBatch(round, cs) =>
            round shouldBe 3
            cs.map(_.contractId)
              .toSet shouldBe provider1InRound.map(_.contractId).toSet ++ provider2InRound
              .map(_.contractId)
              .toSet
          }
          forExactly(1, result) { case RoundBatch(round, cs) =>
            round shouldBe 2
            cs.map(_.contractId)
              .toSet shouldBe provider1OutOfRound.map(_.contractId).toSet ++ provider2OutOfRound
              .map(_.contractId)
              .toSet
          }
        }
      }

    }

    "listValidatorFaucetCouponsGroupedByRound" should {

      "return all validator faucet coupons in a round grouped by round" in {
        val validator1InRound = (1 to 3).map(_ => validatorFaucetCoupon(userParty(1), round = 3))
        val validator2InRound = (1 to 3).map(_ => validatorFaucetCoupon(userParty(2), round = 3))
        val validator1OutOfRound = (1 to 3).map(_ => validatorFaucetCoupon(userParty(1), round = 2))
        val validator2OutOfRound = (1 to 3).map(_ => validatorFaucetCoupon(userParty(2), round = 2))
        val validator1OtherDomain =
          (1 to 3).map(_ => validatorFaucetCoupon(userParty(1), round = 3))
        val validator2OtherDomain =
          (1 to 3).map(_ => validatorFaucetCoupon(userParty(2), round = 3))
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(
            validator1InRound ++ validator2InRound ++ validator1OutOfRound ++ validator2OutOfRound
          )(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          _ <- MonadUtil.sequentialTraverse(
            validator1OtherDomain ++ validator2OtherDomain
          )(
            dummy2Domain.create(_)(store.multiDomainAcsStore)
          )
          result <- store.listValidatorFaucetCouponsGroupedByRound(
            domain = dummyDomain,
            batchSize = PageLimit.tryCreate(1000),
            numBatches = PageLimit.tryCreate(1000),
            unavailablePartiesStore = None,
          )
        } yield {
          result should have size 2
          forExactly(1, result) { case RoundBatch(round, cs) =>
            round shouldBe 2
            cs.map(_.contractId)
              .toSet shouldBe validator1OutOfRound.map(_.contractId).toSet ++ validator2OutOfRound
              .map(_.contractId)
              .toSet
          }
          forExactly(1, result) { case RoundBatch(round, cs) =>
            round shouldBe 3
            cs.map(_.contractId)
              .toSet shouldBe validator2InRound.map(_.contractId).toSet ++ validator1InRound
              .map(_.contractId)
              .toSet
          }
        }
      }
    }

    "listValidatorLivenessActivityRecordsGroupedByRound" should {

      "return all validator liveness activity records in a round grouped by round" in {
        val validator1InRound =
          (1 to 3).map(_ => validatorLivenessActivityRecord(userParty(1), round = 3))
        val validator2InRound =
          (1 to 3).map(_ => validatorLivenessActivityRecord(userParty(2), round = 3))
        val validator1OutOfRound =
          (1 to 3).map(_ => validatorLivenessActivityRecord(userParty(1), round = 2))
        val validator2OutOfRound =
          (1 to 3).map(_ => validatorLivenessActivityRecord(userParty(2), round = 2))
        val validator1OtherDomain =
          (1 to 3).map(_ => validatorLivenessActivityRecord(userParty(1), round = 3))
        val validator2OtherDomain =
          (1 to 3).map(_ => validatorLivenessActivityRecord(userParty(2), round = 3))
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(
            validator1InRound ++ validator2InRound ++ validator1OutOfRound ++ validator2OutOfRound
          )(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          _ <- MonadUtil.sequentialTraverse(
            validator1OtherDomain ++ validator2OtherDomain
          )(
            dummy2Domain.create(_)(store.multiDomainAcsStore)
          )
          result <- store.listValidatorLivenessActivityRecordsGroupedByRound(
            domain = dummyDomain,
            batchSize = PageLimit.tryCreate(1000),
            numBatches = PageLimit.tryCreate(1000),
            unavailablePartiesStore = None,
          )
        } yield {
          result should have size 2
          forExactly(1, result) { case RoundBatch(round, cs) =>
            round shouldBe 2
            cs.map(_.contractId)
              .toSet shouldBe validator1OutOfRound.map(_.contractId).toSet ++ validator2OutOfRound
              .map(_.contractId)
              .toSet
          }
          forExactly(1, result) { case RoundBatch(round, cs) =>
            round shouldBe 3
            cs.map(_.contractId)
              .toSet shouldBe validator2InRound.map(_.contractId).toSet ++ validator1InRound
              .map(_.contractId)
              .toSet
          }
        }
      }
    }

    "getExpiredRewards" in {
      val closedRound = closedMiningRound(dsoParty, 2)
      val validatorFaucet1NotClosed =
        (1 to 3).map(_ => validatorFaucetCoupon(userParty(1), round = 3))
      val validatorFaucet2NotClosed =
        (1 to 3).map(_ => validatorFaucetCoupon(userParty(2), round = 3))
      val validatorFaucet1Closed = (1 to 3).map(_ => validatorFaucetCoupon(userParty(1), round = 2))
      val validatorFaucet2Closed = (1 to 3).map(_ => validatorFaucetCoupon(userParty(2), round = 2))
      val validatorFaucet3Closed = (1 to 3).map(_ => validatorFaucetCoupon(userParty(3), round = 2))

      val validator1NotClosed = (1 to 3).map(_ => validatorRewardCoupon(round = 3, userParty(1)))
      val validator2NotClosed = (1 to 3).map(_ => validatorRewardCoupon(round = 3, userParty(2)))
      val validator1Closed = (1 to 3).map(_ => validatorRewardCoupon(round = 2, userParty(1)))
      val validator2Closed = (1 to 3).map(_ => validatorRewardCoupon(round = 2, userParty(2)))

      val app1NotClosed = (1 to 3).map(_ => appRewardCoupon(round = 3, userParty(1)))
      val app2NotClosed = (1 to 3).map(_ => appRewardCoupon(round = 3, userParty(2)))
      val app1Closed = (1 to 3).map(_ => appRewardCoupon(round = 2, userParty(1)))
      val app2Closed = (1 to 3).map(_ => appRewardCoupon(round = 2, userParty(2)))

      val sv1NotClosed =
        (1 to 3).map(_ => svRewardCoupon(round = 3, userParty(4), userParty(1), 1000))
      val sv2NotClosed =
        (1 to 3).map(_ => svRewardCoupon(round = 3, userParty(4), userParty(2), 1000))
      val sv3NotClosed =
        (1 to 3).map(_ => svRewardCoupon(round = 3, userParty(1), userParty(4), 1000))
      val sv4NotClosed =
        (1 to 3).map(_ => svRewardCoupon(round = 3, userParty(1), userParty(1), 1000))
      val sv1Closed = (1 to 3).map(_ => svRewardCoupon(round = 2, userParty(4), userParty(1), 1000))
      val sv2Closed = (1 to 3).map(_ => svRewardCoupon(round = 2, userParty(4), userParty(2), 1000))
      val sv3Closed = (1 to 3).map(_ => svRewardCoupon(round = 2, userParty(1), userParty(4), 1000))
      val sv4Closed = (1 to 3).map(_ => svRewardCoupon(round = 2, userParty(1), userParty(2), 1000))
      for {
        store <- mkStore()
        _ <- dummyDomain.create(closedRound)(store.multiDomainAcsStore)
        _ <- MonadUtil.sequentialTraverse(
          validatorFaucet1NotClosed ++ validatorFaucet2NotClosed ++ validatorFaucet1Closed ++ validatorFaucet2Closed ++ validatorFaucet3Closed
        )(
          dummyDomain.create(_)(store.multiDomainAcsStore)
        )
        _ <- MonadUtil.sequentialTraverse(
          validator1NotClosed ++ validator2NotClosed ++ validator1Closed ++ validator2Closed
        )(
          dummyDomain.create(_)(store.multiDomainAcsStore)
        )
        _ <- MonadUtil.sequentialTraverse(
          app1NotClosed ++ app2NotClosed ++ app1Closed ++ app2Closed
        )(
          dummyDomain.create(_)(store.multiDomainAcsStore)
        )
        _ <- MonadUtil.sequentialTraverse(
          sv1NotClosed ++ sv2NotClosed ++ sv3NotClosed ++ sv4NotClosed ++ sv1Closed ++ sv2Closed ++ sv3Closed ++ sv4Closed
        )(
          dummyDomain.create(_)(store.multiDomainAcsStore)
        )
        result <- store.getExpiredCouponsInBatchesPerRoundAndCouponType(
          domain = dummyDomain,
          enableExpireValidatorFaucet = true,
          batchSize = PageLimit.tryCreate(1000),
        )
        resultWithIgnoredUserParty <- store.getExpiredCouponsInBatchesPerRoundAndCouponType(
          domain = dummyDomain,
          enableExpireValidatorFaucet = true,
          batchSize = PageLimit.tryCreate(1000),
          unavailablePartiesStore =
            Some(new InMemoryUnavailablePartiesStore(Set(userParty(1), userParty(3)))),
        )
        resultWithoutFaucet <- store.getExpiredCouponsInBatchesPerRoundAndCouponType(
          domain = dummyDomain,
          enableExpireValidatorFaucet = false,
          batchSize = PageLimit.tryCreate(1000),
        )
      } yield {
        result should have size 4
        forAll(result)(_.closedRoundNumber shouldBe 2)
        forExactly(1, result) { batch =>
          batch.validatorCoupons should have size 6
          batch.appCoupons should have size 0
          batch.svRewardCoupons should have size 0
          batch.validatorFaucets should have size 0
        }
        forExactly(1, result) { batch =>
          batch.validatorCoupons should have size 0
          batch.appCoupons should have size 6
          batch.svRewardCoupons should have size 0
          batch.validatorFaucets should have size 0
        }
        forExactly(1, result) { batch =>
          batch.validatorCoupons should have size 0
          batch.appCoupons should have size 0
          batch.svRewardCoupons should have size 12
          batch.validatorFaucets should have size 0
        }
        forExactly(1, result) { batch =>
          batch.validatorCoupons should have size 0
          batch.appCoupons should have size 0
          batch.svRewardCoupons should have size 0
          batch.validatorFaucets should have size 9
        }
        resultWithIgnoredUserParty should have size 4
        forAll(resultWithIgnoredUserParty)(_.closedRoundNumber shouldBe 2)
        forExactly(1, resultWithIgnoredUserParty) { batch =>
          batch.validatorCoupons should have size 3
          batch.appCoupons should have size 0
          batch.svRewardCoupons should have size 0
          batch.validatorFaucets should have size 0
        }
        forExactly(1, resultWithIgnoredUserParty) { batch =>
          batch.validatorCoupons should have size 0
          batch.appCoupons should have size 3
          batch.svRewardCoupons should have size 0
          batch.validatorFaucets should have size 0
        }
        forExactly(1, resultWithIgnoredUserParty) { batch =>
          batch.validatorCoupons should have size 0
          batch.appCoupons should have size 0
          batch.svRewardCoupons should have size 3
          batch.validatorFaucets should have size 0
        }
        forExactly(1, resultWithIgnoredUserParty) { batch =>
          batch.validatorCoupons should have size 0
          batch.appCoupons should have size 0
          batch.svRewardCoupons should have size 0
          batch.validatorFaucets should have size 3
        }
        resultWithoutFaucet should have size 3
        forAll(resultWithoutFaucet)(_.validatorFaucets should have size 0)
      }
    }

    "getExpiredRewards should respect batch size limit" in {
      val closedRound2 = closedMiningRound(dsoParty, 2)
      val closedRound3 = closedMiningRound(dsoParty, 3)
      // Create 6 validator coupons in round 2 and 4 in round 3
      val validatorRound2 = (1 to 6).map(_ => validatorRewardCoupon(round = 2, userParty(1)))
      val validatorRound3 = (1 to 4).map(_ => validatorRewardCoupon(round = 3, userParty(1)))
      for {
        store <- mkStore()
        _ <- dummyDomain.create(closedRound2)(store.multiDomainAcsStore)
        _ <- dummyDomain.create(closedRound3)(store.multiDomainAcsStore)
        _ <- MonadUtil.sequentialTraverse(validatorRound2 ++ validatorRound3)(
          dummyDomain.create(_)(store.multiDomainAcsStore)
        )
        // Use batchSize=3 to limit contracts per round — should return both rounds, each capped at 3
        result <- store.getExpiredCouponsInBatchesPerRoundAndCouponType(
          domain = dummyDomain,
          enableExpireValidatorFaucet = false,
          batchSize = PageLimit.tryCreate(3),
          numBatches = PageLimit.tryCreate(100),
        )
      } yield {
        result should have size 2
        result.head.closedRoundNumber shouldBe 2
        result.head.validatorCoupons should have size 3
        result.last.closedRoundNumber shouldBe 3
        result.last.validatorCoupons should have size 3
      }
    }

    "getExpiredRewards should respect num batches limit" in {
      val closedRound2 = closedMiningRound(dsoParty, 2)
      val closedRound3 = closedMiningRound(dsoParty, 3)
      val validatorRound2 = (1 to 3).map(_ => validatorRewardCoupon(round = 2, userParty(1)))
      val validatorRound3 = (1 to 3).map(_ => validatorRewardCoupon(round = 3, userParty(1)))
      for {
        store <- mkStore()
        _ <- dummyDomain.create(closedRound2)(store.multiDomainAcsStore)
        _ <- dummyDomain.create(closedRound3)(store.multiDomainAcsStore)
        _ <- MonadUtil.sequentialTraverse(validatorRound2 ++ validatorRound3)(
          dummyDomain.create(_)(store.multiDomainAcsStore)
        )
        // Use numBatches=1 to only get 1 round (should be round 2, the oldest)
        result <- store.getExpiredCouponsInBatchesPerRoundAndCouponType(
          domain = dummyDomain,
          enableExpireValidatorFaucet = false,
          batchSize = PageLimit.tryCreate(100),
          numBatches = PageLimit.tryCreate(1),
        )
      } yield {
        result.loneElement.closedRoundNumber shouldBe 2
        result.loneElement.validatorCoupons should have size 3
      }
    }

    "listArchivableClosedMiningRounds" should {

      "return all ClosedMiningRounds without left-over reward coupons and with no ready-to-be-archived confirmation" in {
        val goodClosed = (1 to 3).map(n => closedMiningRound(dsoParty, n.toLong))
        val hasValidatorCoupon = closedMiningRound(dsoParty, round = 4)
        val hasAppCoupon = closedMiningRound(dsoParty, round = 5)
        val hasConfirmation = closedMiningRound(dsoParty, round = 6)
        val hasValidatorLivenessActivityRecord = closedMiningRound(dsoParty, round = 7)
        for {
          store <- mkStore()
          _ <- dummyDomain.create(dsoRules())(store.multiDomainAcsStore)
          _ <- MonadUtil.sequentialTraverse(
            goodClosed :+ hasValidatorCoupon :+ hasAppCoupon :+ hasConfirmation :+ hasValidatorLivenessActivityRecord
          )(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          _ <- dummyDomain.create(validatorFaucetCoupon(userParty(1), round = 3))(
            store.multiDomainAcsStore
          )
          _ <- dummyDomain.create(validatorRewardCoupon(round = 4, userParty(1)))(
            store.multiDomainAcsStore
          )
          _ <- dummyDomain.create(appRewardCoupon(round = 5, userParty(1)))(
            store.multiDomainAcsStore
          )
          _ <- dummyDomain.create(
            confirmation(
              n = 6,
              action = new ARC_AmuletRules(
                new CRARC_MiningRound_Archive(
                  new AmuletRules_MiningRound_Archive(
                    hasConfirmation.contractId
                  )
                )
              ),
            )
          )(store.multiDomainAcsStore)
          _ <- dummyDomain.create(validatorLivenessActivityRecord(userParty(1), round = 7))(
            store.multiDomainAcsStore
          )
          result <- store.listArchivableClosedMiningRounds()
        } yield {
          result.map(_.value) should contain theSameElementsAs goodClosed.map(
            AssignedContract(_, dummyDomain)
          )
        }
      }

      "return ClosedMiningRounds ordered by ingestion order when limited" in {
        // Create 5 archivable closed rounds; ingestion order = round 1, 2, 3, 4, 5
        val allRounds = (1 to 5).map(n => closedMiningRound(dsoParty, n.toLong))
        for {
          store <- mkStore()
          _ <- dummyDomain.create(dsoRules())(store.multiDomainAcsStore)
          _ <- MonadUtil.sequentialTraverse(allRounds)(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          // Query with limit=3: should return the 3 oldest by ingestion order (rounds 1, 2, 3)
          result <- store.listArchivableClosedMiningRounds(limit = PageLimit.tryCreate(3))
        } yield {
          result.map(_.value.contract.payload.round.number) should be(
            Seq(1L, 2L, 3L)
          )
        }
      }

      "skip past rounds with coupons to find archivable rounds beyond the limit" in {
        // 4 rounds with coupons (one coupon type each), then 1 clean round
        val roundsWithCoupons = (1 to 4).map(n => closedMiningRound(dsoParty, n.toLong))
        val cleanRound = closedMiningRound(dsoParty, round = 5)
        for {
          store <- mkStore()
          _ <- dummyDomain.create(dsoRules())(store.multiDomainAcsStore)
          _ <- MonadUtil.sequentialTraverse(roundsWithCoupons :+ cleanRound)(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          _ <- dummyDomain.create(appRewardCoupon(round = 1, userParty(1)))(
            store.multiDomainAcsStore
          )
          _ <- dummyDomain.create(validatorRewardCoupon(round = 2, userParty(1)))(
            store.multiDomainAcsStore
          )
          _ <- dummyDomain.create(
            svRewardCoupon(round = 3, sv = userParty(1), beneficiary = userParty(2), weight = 1L)
          )(store.multiDomainAcsStore)
          _ <- dummyDomain.create(validatorLivenessActivityRecord(userParty(1), round = 4))(
            store.multiDomainAcsStore
          )
          // limit=3: naive approach would fetch rounds 1-3 (all have coupons), return empty.
          result <- store.listArchivableClosedMiningRounds(limit = PageLimit.tryCreate(3))
        } yield {
          result.map(_.value.contract.payload.round.number) should be(Seq(5L))
        }
      }

      "return empty when all closed rounds have coupons" in {
        val allRounds = (1 to 3).map(n => closedMiningRound(dsoParty, n.toLong))
        for {
          store <- mkStore()
          _ <- dummyDomain.create(dsoRules())(store.multiDomainAcsStore)
          _ <- MonadUtil.sequentialTraverse(allRounds)(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          _ <- dummyDomain.create(appRewardCoupon(round = 1, userParty(1)))(
            store.multiDomainAcsStore
          )
          _ <- dummyDomain.create(validatorRewardCoupon(round = 2, userParty(1)))(
            store.multiDomainAcsStore
          )
          _ <- dummyDomain.create(
            svRewardCoupon(round = 3, sv = userParty(1), beneficiary = userParty(2), weight = 1L)
          )(store.multiDomainAcsStore)
          result <- store.listArchivableClosedMiningRounds()
        } yield {
          result shouldBe empty
        }
      }

    }

    "lookupAnsInitialPaymentConfirmationByPaymentIdWithOffset" should {

      "find the confirmation by the initial payment id" in {
        val acceptedConfirmations =
          (1 to 2).map(n =>
            confirmation(
              n,
              ansEntryContextPaymentAction(
                ansEntryContext(n, s"name$n").contractId,
                isAccepted = true,
                new SubscriptionInitialPayment.ContractId(validContractId(n)),
              ),
            )
          )

        val rejectedConfirmations =
          (3 to 4).map(n =>
            confirmation(
              n,
              ansEntryContextPaymentAction(
                ansEntryContext(n, s"name$n").contractId,
                isAccepted = false,
                new SubscriptionInitialPayment.ContractId(validContractId(n)),
              ),
            )
          )
        val unrelatedConfirmation = confirmation(10, addUser666Action)

        def lookupConfirmations(
            lookup: SubscriptionInitialPayment.ContractId => Future[
              QueryResult[Option[Contract[Confirmation.ContractId, Confirmation]]]
            ]
        ) = Future.sequence(
          (1 to 4).map(n =>
            lookup(new SubscriptionInitialPayment.ContractId(validContractId(n))).map(_.value)
          )
        )

        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(
            acceptedConfirmations ++ rejectedConfirmations ++ Seq(unrelatedConfirmation)
          )(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          results <- lookupConfirmations(
            store.lookupAnsInitialPaymentConfirmationByPaymentIdWithOffset(storeSvParty, _)
          )
          acceptedResults <- lookupConfirmations(
            store.lookupAnsAcceptedInitialPaymentConfirmationByPaymentIdWithOffset(storeSvParty, _)
          )
          rejectedResults <- lookupConfirmations(
            store.lookupAnsRejectedInitialPaymentConfirmationByPaymentIdWithOffset(storeSvParty, _)
          )
        } yield {
          results should be((acceptedConfirmations ++ rejectedConfirmations).map(Some(_)))
          acceptedResults should be(acceptedConfirmations.map(Some(_)) ++ Seq(None, None))
          rejectedResults should be(Seq(None, None) ++ rejectedConfirmations.map(Some(_)))
        }
      }
    }

    "listExpiredSvOnboardingRequests" should {

      "return all expired SV onboarding requests" in {
        val expired = (1 to 3).map(n =>
          svOnboardingRequest(
            n.toString,
            userParty(n),
            s"participant-id-${n.toString}",
            n.toString,
            Instant.now().truncatedTo(ChronoUnit.MICROS).minusSeconds(n.toLong * 3600),
          )
        )
        val notExpired =
          (4 to 6).map(n =>
            svOnboardingRequest(
              n.toString,
              userParty(n),
              s"PAR::sv${n.toString}::12345",
              n.toString,
            )
          )
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(expired ++ notExpired)(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          result <- store.listExpiredSvOnboardingRequests(
            CantonTimestamp.now(),
            PageLimit.tryCreate(100),
          )(
            traceContext
          )
        } yield {
          val contracts = result.map(_.contract)
          contracts should contain theSameElementsAs expired
        }
      }

    }

    "listExpiredSvOnboardingConfirmed" should {

      "return all expired SV onboarding confirmations" in {
        val expired = (1 to 3).map(n =>
          svOnboardingConfirmed(
            n.toString,
            userParty(n),
            s"PAR::sv${n.toString}::12345",
            Instant.now().truncatedTo(ChronoUnit.MICROS).minusSeconds(n.toLong * 3600),
          )
        )
        val notExpired =
          (4 to 6).map(n =>
            svOnboardingConfirmed(n.toString, userParty(n), s"PAR::sv${n.toString}::12345")
          )
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(expired ++ notExpired)(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          result <- store.listExpiredSvOnboardingConfirmed(
            CantonTimestamp.now(),
            PageLimit.tryCreate(100),
          )(
            traceContext
          )
        } yield {
          val contracts = result.map(_.contract)
          contracts should contain theSameElementsAs expired
        }
      }

    }

    "listExpiredAnsEntries" should {

      // 1 to 3 expire at time(1..3), 4 to 6 at time(4..6); queries run at time(4).
      def mkAnsEntries(range: Range) =
        range.map(i => ansEntry(userParty(i), s"entry$i", expiresAt = time(i.toLong).toInstant))

      def setupAnsEntries(store: SvDsoStore) = {
        val expired = mkAnsEntries(1 to 3)
        val notExpired = mkAnsEntries(4 to 6)
        MonadUtil
          .sequentialTraverse(expired ++ notExpired)(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          .map(_ => expired)
      }

      "return all expired ans entries" in {
        for {
          store <- mkStore()
          expired <- setupAnsEntries(store)
          result <- store.listExpiredAnsEntries(None)(
            time(4),
            PageLimit.tryCreate(100),
          )(traceContext)
        } yield {
          result.map(_.contract) should contain theSameElementsAs expired
        }
      }

      "filter out ans entries whose user is ignored" in {
        for {
          store <- mkStore()
          expired <- setupAnsEntries(store)
          result <- store.listExpiredAnsEntries(
            Some(new InMemoryUnavailablePartiesStore(Set(userParty(1), userParty(2))))
          )(
            time(4),
            PageLimit.tryCreate(100),
          )(traceContext)
        } yield {
          result.map(_.contract) should contain theSameElementsAs Seq(expired(2))
        }
      }
    }

    "listExpiredAnsSubscriptions" should {

      def setupExpiredSubscriptions(store: SvDsoStore) = {
        // 1 to 3 are expired, 4 to 6 are not
        val data = ((1 to 3).map(n =>
          n -> Instant.now().truncatedTo(ChronoUnit.MICROS).minusSeconds(n * 1000L)
        ) ++ (4 to 6)
          .map(n => n -> Instant.now().truncatedTo(ChronoUnit.MICROS).plusSeconds(n * 1000L)))
          .map { case (n, nextPaymentDueAt) =>
            (ansEntryContext(n, n.toString), subscriptionIdleState(n, nextPaymentDueAt))
          }
        MonadUtil
          .sequentialTraverse(data) { case (contextContract, idleContract) =>
            for {
              _ <- dummyDomain.create(contextContract, createdEventSignatories = Seq(dsoParty))(
                store.multiDomainAcsStore
              )
              _ <- dummyDomain.create(idleContract, createdEventSignatories = Seq(dsoParty))(
                store.multiDomainAcsStore
              )
            } yield ()
          }
          .map(_ => data)
      }

      "return all entries where subscription_next_payment_due_at < now" in {
        for {
          store <- mkStore()
          data <- setupExpiredSubscriptions(store)
        } yield {
          val expected = data
            .take(3)
            .map { case (ctxContract, idleContract) =>
              IdleAnsSubscription(idleContract, ctxContract)
            }
            .reverse
          store
            .listExpiredAnsSubscriptions(
              CantonTimestamp.now(),
              limit = PageLimit.tryCreate(3),
              None,
            )
            .futureValue should be(expected)
        }
      }

      "filter out subscriptions whose sender is in the ignored parties store" in {
        for {
          store <- mkStore()
          data <- setupExpiredSubscriptions(store)
        } yield {
          // n=1 and n=2 are expired but their senders are ignored, only n=3 remains
          val expected = data
            .slice(2, 3)
            .map { case (ctxContract, idleContract) =>
              IdleAnsSubscription(idleContract, ctxContract)
            }
          store
            .listExpiredAnsSubscriptions(
              CantonTimestamp.now(),
              limit = PageLimit.tryCreate(3),
              unavailablePartiesStore = Some(
                new InMemoryUnavailablePartiesStore(Set(userParty(1), userParty(2)))
              ),
            )
            .futureValue should be(expected)
        }
      }

    }

    "listInitialPaymentConfirmationByAnsName" should {

      "find the confirmation by the ans name" in {
        val goodAnsName = ansEntryContext(1, "good")
        val goodConfirmations =
          (1 to 3).map(n => confirmation(n, ansEntryContextPaymentAction(goodAnsName.contractId)))
        val badAnsName = ansEntryContext(2, "bad")
        val badConfirmations =
          (4 to 6).map(n => confirmation(n, ansEntryContextPaymentAction(badAnsName.contractId)))
        val unrelatedConfirmations = (7 to 9).map(n => confirmation(n, addUser666Action))

        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(
            Seq(goodAnsName, badAnsName)
          )(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          _ <- MonadUtil.sequentialTraverse(
            goodConfirmations ++ badConfirmations ++ unrelatedConfirmations
          )(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          result <- store.listInitialPaymentConfirmationByAnsName(
            storeSvParty,
            "good",
          )
        } yield result should contain theSameElementsAs (goodConfirmations)
      }

    }

    "listMemberTrafficContracts" should {

      "list all MemberTraffic contracts of a member" in {
        val namespace = Namespace(Fingerprint.tryFromString(s"dummy"))
        val goodMember = ParticipantId("good", namespace)
        val badMember = MediatorId(UniqueIdentifier.tryCreate("bad", namespace))
        val goodContracts = (1 to 3).map(n => memberTraffic(goodMember, dummyDomain, n.toLong))
        val badContracts = (4 to 6).map(n => memberTraffic(badMember, dummyDomain, n.toLong)) ++
          (7 to 9).map(n => memberTraffic(goodMember, dummy2Domain, n.toLong))
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(
            goodContracts ++ badContracts
          )(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          result <- store.listMemberTrafficContracts(
            StoreMemberId(goodMember),
            dummyDomain,
            PageLimit.tryCreate(100),
          )
        } yield result should contain theSameElementsAs goodContracts
      }

    }

    "listPaymasterTrafficContracts" should {

      "list the paymaster contracts of a dedicated synchronizer" in {
        val member = ParticipantId("member", Namespace(Fingerprint.tryFromString(s"dummy")))
        val goodContracts = (1 to 3).map(n => paymasterTraffic(dummy2Domain, n.toLong))
        val badContracts = (4 to 6).map(n => paymasterTraffic(dummyDomain, n.toLong)) ++
          (7 to 9).map(n => memberTraffic(member, dummy2Domain, n.toLong))
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(
            goodContracts ++ badContracts
          )(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          result <- store.listPaymasterTrafficContracts(
            dummy2Domain,
            PageLimit.tryCreate(100),
          )
        } yield result should contain theSameElementsAs goodContracts
      }

      "skip a contract with an invalid synchronizer id" in {
        val invalidContract = memberTrafficContract("", "not-a-synchronizer-id", 1L, 0L)
        val goodContract = paymasterTraffic(dummy2Domain, 2L)
        for {
          store <- mkStore()
          // ingesting the invalid contract must not fail, so the good one is ingested after it
          _ <- MonadUtil.sequentialTraverse(
            Seq(invalidContract, goodContract)
          )(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          result <- store.listPaymasterTrafficContracts(
            dummy2Domain,
            PageLimit.tryCreate(100),
          )
        } yield result should contain theSameElementsAs Seq(goodContract)
      }

      "include the paymaster contracts at migration id 0 on a later migration" in {
        val member = ParticipantId("member", Namespace(Fingerprint.tryFromString(s"dummy")))
        val laterMigrationId = domainMigrationId + 1
        val paymasterContract = paymasterTraffic(dummy2Domain, 1L)
        val oldMemberContract = memberTraffic(member, dummyDomain, 2L)
        val memberContract = memberTraffic(member, dummyDomain, 3L, laterMigrationId)
        for {
          store <- mkStore(laterMigrationId)
          _ <- MonadUtil.sequentialTraverse(
            Seq(paymasterContract, oldMemberContract, memberContract)
          )(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          paymasterResult <- store.listPaymasterTrafficContracts(
            dummy2Domain,
            PageLimit.tryCreate(100),
          )
          memberResult <- store.listMemberTrafficContracts(
            StoreMemberId(member),
            dummyDomain,
            PageLimit.tryCreate(100),
          )
        } yield {
          paymasterResult should contain theSameElementsAs Seq(paymasterContract)
          memberResult should contain theSameElementsAs Seq(memberContract)
        }
      }

    }

    "getTotalPurchasedMemberTraffic" should {

      "return the sum over all traffic contracts for the member" in {
        val namespace = Namespace(Fingerprint.tryFromString(s"dummy"))
        val goodMember = ParticipantId("good", namespace)
        val badMember = MediatorId(UniqueIdentifier.tryCreate("bad", namespace))
        val goodContracts = (1 to 3).map(n => memberTraffic(goodMember, dummyDomain, n.toLong))
        val badContracts = (4 to 6).map(n => memberTraffic(badMember, dummyDomain, n.toLong)) ++
          (7 to 9).map(n => memberTraffic(goodMember, dummy2Domain, n.toLong))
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

    }

    "listSvRewardState" should {
      "list SvRewardState" in {

        val sv1RewardState1 = svRewardState("sv1")
        val sv1RewardState2 = svRewardState("sv1")
        val sv2RewardState = svRewardState("sv2")
        for {
          store <- mkStore()
          _ <- MonadUtil.sequentialTraverse(Seq(sv1RewardState1, sv1RewardState2, sv2RewardState))(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          sv1RewardStates <- store.listSvRewardStates(
            "sv1",
            PageLimit.tryCreate(Limit.DefaultMaxPageSize),
          )
          sv2RewardStates <- store.listSvRewardStates(
            "sv2",
            PageLimit.tryCreate(Limit.DefaultMaxPageSize),
          )
        } yield {
          sv1RewardStates.map(_.contractId).toSet shouldBe Set(
            sv1RewardState1.contractId,
            sv1RewardState2.contractId,
          )
          sv2RewardStates.map(_.contractId).toSet shouldBe Set(sv2RewardState.contractId)
        }
      }
    }

    "listExpiredTransferPreapprovals" should {

      def mkTransferPreapprovals(n: Range) =
        n.map(i =>
          transferPreapproval(
            userParty(i),
            providerParty(i),
            time(0),
            expiresAt = time(i.toLong),
          )
        )

      def setupTransferPreapprovals(store: SvDsoStore) = {
        val expired = mkTransferPreapprovals(1 to 3)
        val notExpired = mkTransferPreapprovals(4 to 6)
        MonadUtil
          .sequentialTraverse(expired ++ notExpired)(
            dummyDomain.create(_)(store.multiDomainAcsStore)
          )
          .map(_ => expired)
      }

      "return all expired transfer pre-approvals" in {
        for {
          store <- mkStore()
          expired <- setupTransferPreapprovals(store)
          result <- store.listExpiredTransferPreapprovals(None)(
            time(4),
            PageLimit.tryCreate(100),
          )(traceContext)
        } yield {
          result.map(_.contract) should contain theSameElementsAs expired
        }
      }

      "filter out pre-approvals whose receiver or provider is ignored" in {
        for {
          store <- mkStore()
          expired <- setupTransferPreapprovals(store)
          result <- store.listExpiredTransferPreapprovals(
            // n=1 is dropped via its receiver, n=2 via its provider
            Some(new InMemoryUnavailablePartiesStore(Set(userParty(1), providerParty(2))))
          )(
            time(4),
            PageLimit.tryCreate(100),
          )(traceContext)
        } yield {
          result.map(_.contract) should contain theSameElementsAs Seq(expired(2))
        }
      }
    }
  }

  lazy val addUser667Action = new ARC_DsoRules(
    new SRARC_AddSv(
      new DsoRules_AddSv(
        userParty(667).toProtoPrimitive,
        "user667",
        SvUtil.DefaultSV1Weight,
        "user667ParticipantId",
        new Round(1L),
      )
    )
  )

  lazy val removeUserAction = new ARC_DsoRules(
    new SRARC_OffboardSv(new DsoRules_OffboardSv(userParty(666).toProtoPrimitive))
  )

  private def ansEntryContextPaymentAction(
      contextCid: AnsEntryContext.ContractId,
      isAccepted: Boolean = true,
      paymentId: SubscriptionInitialPayment.ContractId =
        new SubscriptionInitialPayment.ContractId(validContractId(1)),
  ): ActionRequiringConfirmation = {
    val appTransferContext = new AppTransferContext(
      new splice.amuletrules.AmuletRules.ContractId(validContractId(1)),
      new splice.round.OpenMiningRound.ContractId(validContractId(1)),
      Optional.empty(),
    )
    new ARC_AnsEntryContext(
      contextCid,
      if (isAccepted)
        new ANSRARC_CollectInitialEntryPayment(
          new AnsEntryContext_CollectInitialEntryPayment(
            paymentId,
            appTransferContext,
            new AnsRules.ContractId(validContractId(1)),
          )
        )
      else
        new ANSRARC_RejectEntryInitialPayment(
          new AnsEntryContext_RejectEntryInitialPayment(
            paymentId,
            appTransferContext,
            new AnsRules.ContractId(validContractId(1)),
          )
        ),
    )
  }

  protected def createMiningRoundsTriple(store: SvDsoStore, startRound: Long = 1L): Future[
    (
        Contract[OpenMiningRound.ContractId, OpenMiningRound],
        Contract[OpenMiningRound.ContractId, OpenMiningRound],
        Contract[OpenMiningRound.ContractId, OpenMiningRound],
    )
  ] = {
    val oldest = openMiningRound(dsoParty, startRound, 1.0)
    val middle = openMiningRound(dsoParty, startRound + 1, 2.0)
    val newest = openMiningRound(dsoParty, startRound + 2, 3.0)
    val all = Random.shuffle(Seq(oldest, middle, newest))
    MonadUtil
      .sequentialTraverse(all)(dummyDomain.create(_)(store.multiDomainAcsStore))
      .map(_ => (oldest, middle, newest))
  }

  private def confirmation(n: Int, action: ActionRequiringConfirmation) = {
    val template = new Confirmation(
      dsoParty.toProtoPrimitive,
      storeSvParty.toProtoPrimitive,
      action,
      Instant.now().truncatedTo(ChronoUnit.MICROS).plusSeconds(3600),
    )
    contract(
      Confirmation.TEMPLATE_ID_WITH_PACKAGE_ID,
      new Confirmation.ContractId(validContractId(n)),
      template,
    )
  }

  def dsoRules(
      svs: java.util.Map[String, SvInfo] = Collections.emptyMap(),
      epoch: Long = 123,
      svOperationsSwitchOverTimes: Map[String, Instant] = Map.empty,
  ) = {
    val newSynchronizerId = "new-domain-id"
    val template = new DsoRules(
      dsoParty.toProtoPrimitive,
      epoch,
      svs,
      Collections.emptyMap(),
      storeSvParty.toProtoPrimitive,
      new DsoRulesConfig(
        1,
        1,
        new RelTime(1),
        new RelTime(1),
        new RelTime(1),
        new RelTime(1),
        new RelTime(1),
        new SynchronizerNodeConfigLimits(new CometBftConfigLimits(1, 1, 1, 1, 1)),
        1,
        new DsoDecentralizedSynchronizerConfig(
          Collections.emptyMap(),
          newSynchronizerId,
          newSynchronizerId,
        ),
        Optional.empty(),
        Optional.empty(), // voteCooldownTime`
        Optional.empty(), // nextScheduledLogicalSynchronizerUpgrade`
        if (svOperationsSwitchOverTimes.isEmpty) Optional.empty()
        else Optional.of(svOperationsSwitchOverTimes.asJava),
        Optional.empty(), // governanceLockManagementConfig
      ),
      Collections.emptyMap(),
      true,
    )

    contract(
      DsoRules.TEMPLATE_ID_WITH_PACKAGE_ID,
      new DsoRules.ContractId(validContractId(1)),
      template,
    )
  }

  private def registeredSynchronizer(paymaster: PartyId, synchronizerId: String) =
    contract(
      DedicatedSynchronizer.TEMPLATE_ID_WITH_PACKAGE_ID,
      new DedicatedSynchronizer.ContractId(nextCid()),
      new DedicatedSynchronizer(
        dsoParty.toProtoPrimitive,
        synchronizerId,
        new DedicatedSynchronizerConfig(
          paymaster.toProtoPrimitive,
          java.math.BigDecimal.ONE.setScale(10),
          java.math.BigDecimal.ONE.setScale(10),
        ),
      ),
    )

  private def paymasterTraffic(
      synchronizerId: SynchronizerId,
      totalPurchased: Long,
  ) = memberTrafficContract("", synchronizerId.toProtoPrimitive, totalPurchased, 0L)

  private def memberTraffic(
      member: Member,
      synchronizerId: SynchronizerId,
      totalPurchased: Long,
      migrationId: Long = domainMigrationId,
  ) = memberTrafficContract(
    member.toProtoPrimitive,
    synchronizerId.toProtoPrimitive,
    totalPurchased,
    migrationId,
  )

  private def memberTrafficContract(
      memberId: String,
      synchronizerId: String,
      totalPurchased: Long,
      migrationId: Long,
  ) = {
    val template = new MemberTraffic(
      dsoParty.toProtoPrimitive,
      memberId,
      synchronizerId,
      migrationId,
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

  private def ansEntry(
      user: PartyId,
      name: String,
      expiresAt: Instant = Instant.now().truncatedTo(ChronoUnit.MICROS).plusSeconds(3600),
  ) = {
    val template = new AnsEntry(
      user.toProtoPrimitive,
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

  private def ansEntryContext(n: Int, name: String) = {
    val template = new AnsEntryContext(
      dsoParty.toProtoPrimitive,
      userParty(n).toProtoPrimitive,
      name,
      s"https://example.com/$name",
      s"Test with $name",
      new SubscriptionRequest.ContractId(validContractId(n, "ab")),
    )

    contract(
      AnsEntryContext.TEMPLATE_ID_WITH_PACKAGE_ID,
      new AnsEntryContext.ContractId(validContractId(n, "cc")),
      template,
    )
  }

  private def subscriptionIdleState(
      n: Int,
      nextPaymentDueAt: Instant,
      entryDescription: String = "Sample fake description",
  ) = {
    val templateId = SubscriptionIdleState.TEMPLATE_ID_WITH_PACKAGE_ID
    val template = new SubscriptionIdleState(
      new Subscription.ContractId(validContractId(n, "aa")),
      new SubscriptionData(
        userParty(n).toProtoPrimitive,
        dsoParty.toProtoPrimitive,
        dsoParty.toProtoPrimitive,
        dsoParty.toProtoPrimitive,
        entryDescription,
      ),
      new SubscriptionPayData(
        new PaymentAmount(numeric(BigDecimal("1")), Unit.AMULETUNIT),
        new RelTime(1_000_000_000L),
        new RelTime(1_000_000L),
      ),
      nextPaymentDueAt,
      new SubscriptionRequest.ContractId(validContractId(n, "ab")),
    )
    contract(
      identifier = templateId,
      contractId = new SubscriptionIdleState.ContractId(s"$domain#$n"),
      payload = template,
    )
  }

  private def governanceLockSubstitution(
      proposer: PartyId,
      lockOwner: PartyId,
      expiresAt: Instant,
      targetSpecification: splice.governancelock.GovernanceLockSpecification =
        fullLockSpecification(
          new splice.governancelock.governancelockkind.GLK_SuperValidatorRightsOwner("sv1")
        ),
      dso: PartyId = dsoParty,
      contractId: String = nextCid(),
      proposers: Option[Seq[PartyId]] = None,
  ): Contract[
    splice.governancelock.substitution.GovernanceLockSubstitution.ContractId,
    splice.governancelock.substitution.GovernanceLockSubstitution,
  ] =
    contract(
      identifier =
        splice.governancelock.substitution.GovernanceLockSubstitution.TEMPLATE_ID_WITH_PACKAGE_ID,
      contractId =
        new splice.governancelock.substitution.GovernanceLockSubstitution.ContractId(contractId),
      payload = new splice.governancelock.substitution.GovernanceLockSubstitution(
        new splice.governancelock.GovernanceLockKey(
          dso.toProtoPrimitive,
          lockOwner.toProtoPrimitive,
          targetSpecification,
        ),
        proposer.toProtoPrimitive,
        BigDecimal(10).bigDecimal,
        Optional.empty(),
        Instant.EPOCH,
        expiresAt,
        Optional.empty(),
        proposers.map(_.map(_.toProtoPrimitive).asJava).toJava,
        Optional.empty(),
        Optional.empty(),
      ),
    )

  protected def featuredAppUnderlockInstruction(
      provider: PartyId,
      underlocked: Boolean = true,
      expiresAt: Instant = time(2).toInstant,
      dso: PartyId = dsoParty,
      contractId: String = nextCid(),
  ): Contract[
    splice.dso.instruction.FeaturedAppUnderlockInstruction.ContractId,
    splice.dso.instruction.FeaturedAppUnderlockInstruction,
  ] =
    contract(
      identifier =
        splice.dso.instruction.FeaturedAppUnderlockInstruction.TEMPLATE_ID_WITH_PACKAGE_ID,
      contractId = new splice.dso.instruction.FeaturedAppUnderlockInstruction.ContractId(
        contractId
      ),
      payload = new splice.dso.instruction.FeaturedAppUnderlockInstruction(
        dso.toProtoPrimitive,
        provider.toProtoPrimitive,
        underlocked,
        expiresAt,
      ),
    )

  private def svOnboardingRequest(
      name: String,
      candidate: PartyId,
      participantId: String,
      token: String,
      expiry: Instant = Instant.now().truncatedTo(ChronoUnit.MICROS).plusSeconds(3600),
  ) = {
    val template = new SvOnboardingRequest(
      name,
      candidate.toProtoPrimitive,
      participantId,
      token,
      storeSvParty.toProtoPrimitive,
      dsoParty.toProtoPrimitive,
      expiry,
    )

    contract(
      SvOnboardingRequest.TEMPLATE_ID_WITH_PACKAGE_ID,
      new SvOnboardingRequest.ContractId(nextCid()),
      template,
    )
  }

  private def svOnboardingConfirmed(
      name: String,
      candidate: PartyId,
      participantId: String,
      expiry: Instant = Instant.now().truncatedTo(ChronoUnit.MICROS).plusSeconds(3600),
  ) = {
    val template = new SvOnboardingConfirmed(
      candidate.toProtoPrimitive,
      name,
      SvUtil.DefaultSV1Weight,
      participantId,
      "reason",
      dsoParty.toProtoPrimitive,
      expiry,
    )

    contract(
      SvOnboardingConfirmed.TEMPLATE_ID_WITH_PACKAGE_ID,
      new SvOnboardingConfirmed.ContractId(nextCid()),
      template,
    )
  }

  protected def mkStore(): Future[SvDsoStore]

  protected def mkStore(migrationId: Long): Future[SvDsoStore]

  /** The kinds of unavailable parties store to test the queries with. Each factory returns a
    * store in which the given parties are unavailable.
    */
  protected def unavailablePartiesStores
      : Seq[(String, Set[PartyId] => Future[UnavailablePartiesStore])] =
    Seq("in-memory" -> { (parties: Set[PartyId]) =>
      Future.successful(new InMemoryUnavailablePartiesStore(parties))
    })

  lazy val acsOffset = nextOffset()
  lazy val domain = dummyDomain.toProtoPrimitive
  lazy val storeSvParty = providerParty(42)
}

class DbSvDsoStoreTest
    extends SvDsoStoreTest
    with HasActorSystem
    with SplicePostgresTest
    with AcsJdbcTypes
    with AcsTables {

  override protected def mkStore(): Future[DbSvDsoStore] = mkStore(domainMigrationId)

  override protected def mkStore(migrationId: Long): Future[DbSvDsoStore] = {
    val packageSignatures =
      ResourceTemplateDecoder.loadPackageSignaturesFromResources(
        DarResources.amulet.all ++
          DarResources.validatorLifecycle.all ++
          DarResources.dsoGovernance.all
      )
    implicit val templateJsonDecoder: TemplateJsonDecoder =
      new ResourceTemplateDecoder(packageSignatures, loggerFactory)

    for {
      store <- DbSvDsoStore.create(
        SvStore.Key(storeSvParty, dsoParty),
        storage,
        loggerFactory,
        RetryProvider(loggerFactory, timeouts, FutureSupervisor.Noop, NoOpMetricsFactory),
        migrationId,
        synchronizerId = dummyDomain,
        participantId = mkParticipantId("SvDsoStoreTest"),
        IngestionConfig(),
        defaultLimit = HardLimit.tryCreate(Limit.DefaultMaxPageSize),
      )(parallelExecutionContext, implicitly, implicitly, implicitly)
      _ <- store.multiDomainAcsStore.testIngestionSink.initialize(mockLedgerConnection())
      _ <- store.multiDomainAcsStore.testIngestionSink
        .ingestAcs(acsOffset, Seq.empty)
      _ <- store.domains.ingestionSink.ingestConnectedDomains(
        Map(SynchronizerAlias.tryCreate(domain) -> dummyDomain)
      )
    } yield store
  }

  private def mkUnavailablePartiesStore(): Future[DbUnavailablePartiesStore] =
    DbUnavailablePartiesStore(
      StoreDescriptor(
        version = 1,
        name = s"SvDsoStoreTestUnavailableParties-${java.util.UUID.randomUUID()}",
        party = dsoParty,
        participant = mkParticipantId("SvDsoStoreTest"),
        key = Map(),
      ),
      storage,
      NonNegativeFiniteDuration(1.hour),
      NonNegativeFiniteDuration(24.hours),
      wallClock,
      Set.empty,
      loggerFactory,
    )

  override protected def unavailablePartiesStores
      : Seq[(String, Set[PartyId] => Future[UnavailablePartiesStore])] =
    super.unavailablePartiesStores :+ ("DB-backed" -> { (parties: Set[PartyId]) =>
      for {
        store <- mkUnavailablePartiesStore()
        _ <- store.addParties(parties.toSeq)
      } yield store
    })

  "queries with a DB-backed unavailable parties store" should {

    "exclude locked amulets by owner and by lock holder" in {
      val ownerIgnored = lockedAmulet(userParty(1), 1.0, 1, 1.0, holders = Seq(userParty(4)))
      val holderIgnored = lockedAmulet(userParty(2), 1.0, 1, 1.0, holders = Seq(userParty(1)))
      val healthy = lockedAmulet(userParty(3), 1.0, 1, 1.0, holders = Seq(userParty(3)))
      val noHolders = lockedAmulet(userParty(3), 1.0, 1, 1.0)
      for {
        store <- mkStore()
        unavailable <- mkUnavailablePartiesStore()
        inMemory = new InMemoryUnavailablePartiesStore(Set(userParty(1)))
        _ <- dummyDomain.create(dsoRules())(store.multiDomainAcsStore)
        _ <- createMiningRoundsTriple(store, startRound = 3L)
        _ <- MonadUtil.sequentialTraverse(Seq(ownerIgnored, holderIgnored, healthy, noHolders))(
          dummyDomain.create(_)(store.multiDomainAcsStore)
        )
        _ <- unavailable.addParties(Seq(userParty(1)))
        withDb <- store.listLockedExpiredAmulets(Some(unavailable))(
          CantonTimestamp.now(),
          PageLimit.tryCreate(100),
        )(traceContext)
        withInMemory <- store.listLockedExpiredAmulets(Some(inMemory))(
          CantonTimestamp.now(),
          PageLimit.tryCreate(100),
        )(traceContext)
      } yield {
        withDb.map(_.contract) should contain theSameElementsAs Seq(healthy, noHolders)
        withInMemory.map(_.contract) should contain theSameElementsAs Seq(healthy, noHolders)
      }
    }

    "return the same expired coupons as the in-memory store" in {
      val closedRound = closedMiningRound(dsoParty, 2)
      val faucets = (1 to 3).map(n => validatorFaucetCoupon(userParty(n), round = 2))
      val validators = (1 to 3).map(n => validatorRewardCoupon(round = 2, userParty(n)))
      val apps = (1 to 3).map(n => appRewardCoupon(round = 2, userParty(n)))
      val svs = (1 to 3).flatMap(n =>
        Seq(
          svRewardCoupon(round = 2, userParty(4), userParty(n), 1000),
          svRewardCoupon(round = 2, userParty(n), userParty(4), 1000),
        )
      )
      def summarize(
          batches: Seq[org.lfdecentralizedtrust.splice.sv.store.ExpiredRewardCouponsBatch]
      ) =
        batches
          .map(b =>
            (
              b.closedRoundNumber,
              b.validatorCoupons.map(_.contractId.contractId).toSet,
              b.appCoupons.map(_.contractId.contractId).toSet,
              b.svRewardCoupons.map(_.contractId.contractId).toSet,
              b.validatorFaucets.map(_.contractId.contractId).toSet,
            )
          )
          .toSet
      for {
        store <- mkStore()
        unavailable <- mkUnavailablePartiesStore()
        inMemory = new InMemoryUnavailablePartiesStore(Set(userParty(1)))
        _ <- dummyDomain.create(closedRound)(store.multiDomainAcsStore)
        _ <- MonadUtil.sequentialTraverse(faucets)(dummyDomain.create(_)(store.multiDomainAcsStore))
        _ <- MonadUtil.sequentialTraverse(validators)(
          dummyDomain.create(_)(store.multiDomainAcsStore)
        )
        _ <- MonadUtil.sequentialTraverse(apps)(dummyDomain.create(_)(store.multiDomainAcsStore))
        _ <- MonadUtil.sequentialTraverse(svs)(dummyDomain.create(_)(store.multiDomainAcsStore))
        _ <- unavailable.addParties(Seq(userParty(1)))
        unfiltered <- store.getExpiredCouponsInBatchesPerRoundAndCouponType(
          domain = dummyDomain,
          enableExpireValidatorFaucet = true,
          batchSize = PageLimit.tryCreate(1000),
        )
        withDb <- store.getExpiredCouponsInBatchesPerRoundAndCouponType(
          domain = dummyDomain,
          enableExpireValidatorFaucet = true,
          unavailablePartiesStore = Some(unavailable),
          batchSize = PageLimit.tryCreate(1000),
        )
        withInMemory <- store.getExpiredCouponsInBatchesPerRoundAndCouponType(
          domain = dummyDomain,
          enableExpireValidatorFaucet = true,
          unavailablePartiesStore = Some(inMemory),
          batchSize = PageLimit.tryCreate(1000),
        )
      } yield {
        summarize(withDb) should not be summarize(unfiltered)
        summarize(withDb) shouldBe summarize(withInMemory)
        // sv coupons are dropped when either the sv or the beneficiary is unavailable
        withDb.flatMap(_.svRewardCoupons) should have size 4
      }
    }

    "return the same featured app activity markers as the in-memory store" in {
      val markers = (1 to 3).map(n => appActivityMarker(provider = providerParty(n))) ++
        (1 to 3).map(n =>
          appActivityMarker(provider = providerParty(n), beneficiary = Some(providerParty(1)))
        )
      for {
        store <- mkStore()
        unavailable <- mkUnavailablePartiesStore()
        inMemory = new InMemoryUnavailablePartiesStore(Set(providerParty(1)))
        _ <- MonadUtil.sequentialTraverse(markers)(
          dummyDomain.create(_)(store.multiDomainAcsStore)
        )
        _ <- unavailable.addParties(Seq(providerParty(1)))
        countsDb <- MonadUtil.sequentialTraverse(Seq.range(0, 5))(t =>
          store.featuredAppActivityMarkerCountAboveOrEqualTo(t, Some(unavailable))
        )
        countsInMemory <- MonadUtil.sequentialTraverse(Seq.range(0, 5))(t =>
          store.featuredAppActivityMarkerCountAboveOrEqualTo(t, Some(inMemory))
        )
        listedDb <- store.listFeaturedAppActivityMarkersByContractIdHash(
          Int.MinValue,
          Int.MaxValue,
          100,
          Some(unavailable),
        )
        listedInMemory <- store.listFeaturedAppActivityMarkersByContractIdHash(
          Int.MinValue,
          Int.MaxValue,
          100,
          Some(inMemory),
        )
      } yield {
        // only the markers of providers 2 and 3 with their own beneficiary remain
        listedDb.map(_.contractId) should contain theSameElementsAs
          markers
            .filter(m =>
              m.payload.provider != providerParty(1).toProtoPrimitive &&
                m.payload.beneficiary != providerParty(1).toProtoPrimitive
            )
            .map(_.contractId)
        listedDb.map(_.contractId) should contain theSameElementsAs listedInMemory.map(
          _.contractId
        )
        countsDb shouldBe countsInMemory
      }
    }

    "scope unavailable parties by store id" in {
      val ofOtherStore = amulet(userParty(1), 1.0, 2, 1.0)
      for {
        store <- mkStore()
        unavailable <- mkUnavailablePartiesStore()
        other <- mkUnavailablePartiesStore()
        _ <- dummyDomain.create(dsoRules())(store.multiDomainAcsStore)
        _ <- createMiningRoundsTriple(store, startRound = 4L)
        _ <- dummyDomain.create(ofOtherStore)(store.multiDomainAcsStore)
        _ <- other.addParties(Seq(userParty(1)))
        ignoredByOther <- store.listExpiredAmulets(Some(other))(
          CantonTimestamp.now(),
          PageLimit.tryCreate(100),
        )(traceContext)
        ignoredByNeither <- store.listExpiredAmulets(Some(unavailable))(
          CantonTimestamp.now(),
          PageLimit.tryCreate(100),
        )(traceContext)
      } yield {
        ignoredByOther shouldBe empty
        ignoredByNeither.map(_.contract) should contain theSameElementsAs Seq(ofOtherStore)
      }
    }
  }

  "listExpiredAmulets with a DB-backed unavailable parties store" should {

    "exclude only parties inside their ignore window" in {
      val active = userParty(1)
      val lapsed = userParty(2)
      val healthy = userParty(3)
      val activeAmulet = amulet(active, 1.0, 2, 1.0)
      val lapsedAmulet = amulet(lapsed, 1.0, 2, 1.0)
      val healthyAmulet = amulet(healthy, 1.0, 2, 1.0)
      val oneHourMicros = 3600L * 1_000_000L
      val nowMicros = wallClock.now.toMicros
      for {
        store <- mkStore()
        unavailable <- mkUnavailablePartiesStore()
        _ <- dummyDomain.create(dsoRules())(store.multiDomainAcsStore)
        _ <- createMiningRoundsTriple(store, startRound = 4L)
        _ <- MonadUtil.sequentialTraverse(Seq(activeAmulet, lapsedAmulet, healthyAmulet))(
          dummyDomain.create(_)(store.multiDomainAcsStore)
        )
        list = store.listExpiredAmulets(Some(unavailable))
        before <- list(CantonTimestamp.now(), PageLimit.tryCreate(100))(traceContext)
        // lapsed: ignored 2h ago for 1h; active: ignored just now for 1h
        _ <- unavailable.addPartiesAt(Seq(lapsed), nowMicros - 2 * oneHourMicros)
        _ <- unavailable.addParties(Seq(active))
        after <- list(CantonTimestamp.now(), PageLimit.tryCreate(100))(traceContext)
        _ <- unavailable.removeParties(Seq(active))
        restored <- list(CantonTimestamp.now(), PageLimit.tryCreate(100))(traceContext)
      } yield {
        before.map(_.contract) should contain theSameElementsAs
          Seq(activeAmulet, lapsedAmulet, healthyAmulet)
        after.map(_.contract) should contain theSameElementsAs Seq(lapsedAmulet, healthyAmulet)
        restored.map(_.contract) should contain theSameElementsAs
          Seq(activeAmulet, lapsedAmulet, healthyAmulet)
      }
    }
  }

  "listProvisionalGovernanceLocksWithFeaturedAppRightSample" should {

    "return only provisional locks whose provider has a live FeaturedAppRight" in {
      val readyProvider = userParty(1)
      val readyLock = governanceLock(
        userParty(2),
        amount = BigDecimal(10),
        kind = new splice.governancelock.governancelockkind.GLK_ProvisionalFeaturedApp(
          readyProvider.toProtoPrimitive
        ),
      )
      val readyRight = featuredAppRight(readyProvider)

      val notReadyProvider = userParty(3)
      val notReadyLock = governanceLock(
        userParty(4),
        amount = BigDecimal(20),
        kind = new splice.governancelock.governancelockkind.GLK_ProvisionalFeaturedApp(
          notReadyProvider.toProtoPrimitive
        ),
      )
      // No matching FeaturedAppRight is created for notReadyProvider.

      val confirmedProvider = userParty(5)
      val confirmedLock = governanceLock(
        userParty(6),
        amount = BigDecimal(30),
        kind = new splice.governancelock.governancelockkind.GLK_FeaturedApp(
          confirmedProvider.toProtoPrimitive
        ),
      )
      val confirmedRight = featuredAppRight(confirmedProvider)
      // confirmedLock has a matching right but isn't provisional, so it should be excluded.

      // Defense in depth: vesting provisional FA locks should never be created in practice,
      // and `GovernanceLock_DsoConvertProvisionalFeaturedAppLock` calls `requireFullLock`,
      // so they must not be returned here.
      val vestingProvider = userParty(7)
      val vestingLock = governanceLock(
        userParty(8),
        amount = BigDecimal(40),
        kind = new splice.governancelock.governancelockkind.GLK_ProvisionalFeaturedApp(
          vestingProvider.toProtoPrimitive
        ),
        vestingEndTime = Some(time(1).toInstant),
      )
      val vestingLockProviderRight = featuredAppRight(vestingProvider)

      for {
        store <- mkStore()
        _ <- dummyDomain.create(dsoRules())(store.multiDomainAcsStore)
        _ <- dummyDomain.create(readyLock)(store.multiDomainAcsStore)
        _ <- dummyDomain.create(readyRight)(store.multiDomainAcsStore)
        _ <- dummyDomain.create(notReadyLock)(store.multiDomainAcsStore)
        _ <- dummyDomain.create(confirmedLock)(store.multiDomainAcsStore)
        _ <- dummyDomain.create(confirmedRight)(store.multiDomainAcsStore)
        _ <- dummyDomain.create(vestingLock)(store.multiDomainAcsStore)
        _ <- dummyDomain.create(vestingLockProviderRight)(store.multiDomainAcsStore)
        result <- store.listProvisionalGovernanceLocksWithFeaturedAppRightSample()(
          CantonTimestamp.now(),
          PageLimit.tryCreate(100),
        )(traceContext)
      } yield {
        result.map(_.contract.contractId) should
          contain theSameElementsAs Seq(readyLock.contractId)
      }
    }

    "not return duplicate rows when a provider has more than one live FeaturedAppRight" in {
      val provider = userParty(1)
      val lock = governanceLock(
        userParty(2),
        amount = BigDecimal(10),
        kind = new splice.governancelock.governancelockkind.GLK_ProvisionalFeaturedApp(
          provider.toProtoPrimitive
        ),
      )
      val right1 = featuredAppRight(provider)
      val right2 = featuredAppRight(provider)

      for {
        store <- mkStore()
        _ <- dummyDomain.create(dsoRules())(store.multiDomainAcsStore)
        _ <- dummyDomain.create(lock)(store.multiDomainAcsStore)
        _ <- dummyDomain.create(right1)(store.multiDomainAcsStore)
        _ <- dummyDomain.create(right2)(store.multiDomainAcsStore)
        result <- store.listProvisionalGovernanceLocksWithFeaturedAppRightSample()(
          CantonTimestamp.now(),
          PageLimit.tryCreate(100),
        )(traceContext)
      } yield {
        result.map(_.contract.contractId) should contain theSameElementsAs Seq(lock.contractId)
      }
    }

    "respects ignored parties" in {
      def makeLock(
          owner: PartyId,
          provider: PartyId,
          unlockControllers: Option[Seq[Seq[PartyId]]] = None,
          substitutionControllers: Option[Seq[Seq[PartyId]]] = None,
          vestingControllers: Option[Seq[Seq[PartyId]]] = None,
          featuredAppProviderIsObserver: Option[Boolean] = None,
      ) = governanceLock(
        owner,
        amount = BigDecimal(10),
        kind = new splice.governancelock.governancelockkind.GLK_ProvisionalFeaturedApp(
          provider.toProtoPrimitive
        ),
        unlockControllers = unlockControllers,
        substitutionControllers = substitutionControllers,
        vestingControllers = vestingControllers,
        featuredAppProviderIsObserver = featuredAppProviderIsObserver,
      )

      val ownerA = userParty(1)
      val ownerB = userParty(2)
      val ownerC = userParty(3)
      val providerA = userParty(4)
      val providerB = userParty(5)
      val providerC = userParty(6)
      // Each lock has a custom controller in a different controller field
      val unlockController = userParty(7)
      val substitutionController = userParty(8)
      val vestingController = userParty(9)
      val lockA = makeLock(
        ownerA,
        providerA,
        unlockControllers = Some(Seq(Seq(unlockController))),
      )
      val lockANotObserver = makeLock(
        ownerA,
        providerA,
        unlockControllers = Some(Seq(Seq(unlockController))),
        featuredAppProviderIsObserver = Some(false),
      )
      val lockB = makeLock(
        ownerB,
        providerB,
        // The controller is in the second controller set
        substitutionControllers = Some(Seq(Seq(ownerB), Seq(substitutionController))),
      )
      val lockBNotObserver = makeLock(
        ownerB,
        providerB,
        substitutionControllers = Some(Seq(Seq(ownerB), Seq(substitutionController))),
        featuredAppProviderIsObserver = Some(false),
      )
      val lockC = makeLock(
        ownerC,
        providerC,
        vestingControllers = Some(Seq(Seq(vestingController))),
      )
      val lockCNotObserver = makeLock(
        ownerC,
        providerC,
        vestingControllers = Some(Seq(Seq(vestingController))),
        featuredAppProviderIsObserver = Some(false),
      )

      def listIgnoring(store: SvDsoStore, ignoredParties: PartyId*) =
        store
          .listProvisionalGovernanceLocksWithFeaturedAppRightSample(
            Option.when(ignoredParties.nonEmpty)(
              new InMemoryUnavailablePartiesStore(ignoredParties.toSet)
            )
          )(CantonTimestamp.now(), PageLimit.tryCreate(100))(traceContext)
          .map(_.map(_.contract.contractId))

      for {
        store <- mkStore()
        _ <- dummyDomain.create(dsoRules())(store.multiDomainAcsStore)
        _ <- MonadUtil.sequentialTraverse(
          Seq(lockA, lockANotObserver, lockB, lockBNotObserver, lockC, lockCNotObserver)
        )(dummyDomain.create(_)(store.multiDomainAcsStore))
        _ <- MonadUtil.sequentialTraverse(
          Seq(providerA, providerB, providerC)
        )(provider => dummyDomain.create(featuredAppRight(provider))(store.multiDomainAcsStore))
        result <- listIgnoring(store)
        resultNoOwnerA <- listIgnoring(store, ownerA)
        resultNoOwners <- listIgnoring(store, ownerA, ownerB, ownerC)
        resultNoProviderA <- listIgnoring(store, providerA)
        resultNoProviders <- listIgnoring(store, providerA, providerB, providerC)
        resultNoUnlockController <- listIgnoring(store, unlockController)
        resultNoSubstitutionController <- listIgnoring(store, substitutionController)
        resultNoVestingController <- listIgnoring(store, vestingController)
        resultNoControllers <- listIgnoring(
          store,
          unlockController,
          substitutionController,
          vestingController,
        )
      } yield {
        result should contain theSameElementsAs Seq(
          lockA,
          lockANotObserver,
          lockB,
          lockBNotObserver,
          lockC,
          lockCNotObserver,
        ).map(_.contractId)
        resultNoOwnerA should contain theSameElementsAs
          Seq(lockB, lockBNotObserver, lockC, lockCNotObserver).map(_.contractId)
        resultNoOwners shouldBe empty
        resultNoProviderA should contain theSameElementsAs
          Seq(lockANotObserver, lockB, lockBNotObserver, lockC, lockCNotObserver).map(_.contractId)
        resultNoProviders should contain theSameElementsAs
          Seq(lockANotObserver, lockBNotObserver, lockCNotObserver).map(_.contractId)
        resultNoUnlockController should contain theSameElementsAs
          Seq(lockB, lockBNotObserver, lockC, lockCNotObserver).map(_.contractId)
        resultNoSubstitutionController should contain theSameElementsAs
          Seq(lockA, lockANotObserver, lockC, lockCNotObserver).map(_.contractId)
        resultNoVestingController should contain theSameElementsAs
          Seq(lockA, lockANotObserver, lockB, lockBNotObserver).map(_.contractId)
        resultNoControllers shouldBe empty
      }
    }

  }

  "listFeaturedAppUnderlockInstructionSample" should {

    def listPairs(store: SvDsoStore, limit: Int = 100, includeSuspensions: Boolean = true) = store
      .listFeaturedAppUnderlockInstructionSample(PageLimit.tryCreate(limit), includeSuspensions)(
        traceContext
      )
      .map(_.map(r => r.instruction.contractId -> r.featuredAppRightCid))

    "return only instructions whose provider has a live FeaturedAppRight, paired with that right" in {
      val featuredProvider = userParty(1)
      val featuredRight = featuredAppRight(featuredProvider)
      val underlocked =
        featuredAppUnderlockInstruction(featuredProvider, underlocked = true)
      // An instruction reporting a recovery is listed just like one
      // reporting an underlock.
      val recovered =
        featuredAppUnderlockInstruction(featuredProvider, underlocked = false)
      // An expired instruction is still listed: executing it is allowed.
      val expired = featuredAppUnderlockInstruction(
        featuredProvider,
        expiresAt = time(0).toInstant,
      )
      // No FeaturedAppRight is created for this provider, so its
      // instruction cannot be executed and must not be listed.
      val unfeaturedInstruction = featuredAppUnderlockInstruction(userParty(2))
      // The 'dso' party differs from mkStore()'s, so this is never ingested.
      val otherDsoInstruction =
        featuredAppUnderlockInstruction(featuredProvider, dso = userParty(4))

      for {
        store <- mkStore()
        _ <- dummyDomain.create(dsoRules())(store.multiDomainAcsStore)
        _ <- dummyDomain.create(featuredRight)(store.multiDomainAcsStore)
        _ <- MonadUtil.sequentialTraverse(
          Seq(
            underlocked,
            recovered,
            expired,
            unfeaturedInstruction,
            otherDsoInstruction,
          )
        )(dummyDomain.create(_)(store.multiDomainAcsStore))
        result <- listPairs(store)
      } yield {
        result should contain theSameElementsAs Seq(
          underlocked.contractId -> featuredRight.contractId,
          recovered.contractId -> featuredRight.contractId,
          expired.contractId -> featuredRight.contractId,
        )
      }
    }

    "return only recovery instructions unless suspensions are included" in {
      val provider = userParty(1)
      val right = featuredAppRight(provider)
      val underlocked = featuredAppUnderlockInstruction(provider, underlocked = true)
      val recovered = featuredAppUnderlockInstruction(provider, underlocked = false)
      for {
        store <- mkStore()
        _ <- dummyDomain.create(dsoRules())(store.multiDomainAcsStore)
        _ <- dummyDomain.create(right)(store.multiDomainAcsStore)
        _ <- MonadUtil.sequentialTraverse(Seq(underlocked, recovered))(
          dummyDomain.create(_)(store.multiDomainAcsStore)
        )
        withoutSuspensions <- listPairs(store, includeSuspensions = false)
        withSuspensions <- listPairs(store, includeSuspensions = true)
      } yield {
        withoutSuspensions shouldBe Seq(recovered.contractId -> right.contractId)
        withSuspensions should contain theSameElementsAs Seq(
          underlocked.contractId -> right.contractId,
          recovered.contractId -> right.contractId,
        )
      }
    }

    "return a single (instruction, right) pair right when its provider has more than one live Featuredright" in {
      val provider = userParty(1)
      val instruction = featuredAppUnderlockInstruction(provider)
      val rights = Seq(featuredAppRight(provider), featuredAppRight(provider))

      for {
        store <- mkStore()
        _ <- dummyDomain.create(dsoRules())(store.multiDomainAcsStore)
        _ <- dummyDomain.create(instruction)(store.multiDomainAcsStore)
        _ <- MonadUtil.sequentialTraverse(rights)(
          dummyDomain.create(_)(store.multiDomainAcsStore)
        )
        result <- listPairs(store)
      } yield {
        result.map(_._1) shouldBe Seq(instruction.contractId)
        rights.map(_.contractId) should contain(result.head._2)
      }
    }

    def createFiveInstructions(store: SvDsoStore) = {
      val provider = userParty(1)
      val instructions =
        (1 to 5).map(_ => featuredAppUnderlockInstruction(provider))
      for {
        _ <- dummyDomain.create(dsoRules())(store.multiDomainAcsStore)
        _ <- dummyDomain.create(featuredAppRight(provider))(
          store.multiDomainAcsStore
        )
        _ <- MonadUtil.sequentialTraverse(instructions)(
          dummyDomain.create(_)(store.multiDomainAcsStore)
        )
      } yield instructions.map(_.contractId)
    }

    "return at most limit instructions" in {
      for {
        store <- mkStore()
        all <- createFiveInstructions(store)
        result <- listPairs(store, limit = 2)
      } yield {
        result should have size 2
        all should contain allElementsOf result.map(_._1)
      }
    }

    "sample different instructions across calls" in {
      for {
        store <- mkStore()
        _ <- createFiveInstructions(store)
        // An ordered query returns the same instruction every time; a
        // random one does so 20 times in a row with probability 5 * 5^-20.
        results <- MonadUtil.sequentialTraverse(1 to 20)(_ => listPairs(store, limit = 1))
      } yield {
        results.foreach(_ should have size 1)
        results.flatten.map(_._1).distinct.size should be > 1
      }
    }
  }

  "listExpiredFeaturedAppUnderlockInstructions" should {

    def cidsAt(store: SvDsoStore, now: CantonTimestamp, limit: Int = 10) =
      store
        .listExpiredFeaturedAppUnderlockInstructions(
          now,
          PageLimit.tryCreate(limit),
        )(TraceContext.empty)
        .futureValue
        .map(_.contract.contractId)

    "return expired instructions, whether or not their provider has a right" in {
      val unfeatured = featuredAppUnderlockInstruction(userParty(1))
      val featured = featuredAppUnderlockInstruction(userParty(3))
      val later = featuredAppUnderlockInstruction(
        userParty(2),
        expiresAt = time(4).toInstant,
      )
      val otherDso =
        featuredAppUnderlockInstruction(userParty(1), dso = userParty(4))
      for {
        store <- mkStore()
        _ <- dummyDomain.create(featuredAppRight(userParty(3)))(
          store.multiDomainAcsStore
        )
        _ <- MonadUtil.sequentialTraverse(
          Seq(unfeatured, featured, later, otherDso)
        )(dummyDomain.create(_)(store.multiDomainAcsStore))
      } yield {
        // An instruction is not expired at its own expiresAt.
        cidsAt(store, time(2)) shouldBe empty
        cidsAt(store, time(3)) should contain theSameElementsAs Seq(
          unfeatured.contractId,
          featured.contractId,
        )
        cidsAt(store, time(5)) should contain theSameElementsAs Seq(
          unfeatured.contractId,
          featured.contractId,
          later.contractId,
        )
      }
    }

    "return at most limit instructions" in {
      val instructions =
        (1 to 3).map(i => featuredAppUnderlockInstruction(userParty(i)))
      for {
        store <- mkStore()
        _ <- MonadUtil.sequentialTraverse(instructions)(
          dummyDomain.create(_)(store.multiDomainAcsStore)
        )
      } yield {
        val result = cidsAt(store, time(3), limit = 2)
        result should have size 2
        instructions.map(_.contractId) should contain allElementsOf result
      }
    }
  }

  "listFeaturedAppUnderlockStatusChanges" should {

    // Different thresholds per kind so the tests show which one applies
    val enforced = FeaturedAppUnderlockConfig(
      enforcementEnabled = true,
      basicLockThreshold = BigDecimal(100),
      assetMovingLockThreshold = BigDecimal(200),
      assetLockThreshold = BigDecimal(500),
    )
    val suspendedAt = Some(time(1).toInstant)

    def faLock(provider: PartyId, amount: BigDecimal, vesting: Boolean = false) =
      governanceLock(
        userParty(100),
        amount = amount,
        kind = new splice.governancelock.governancelockkind.GLK_FeaturedApp(
          provider.toProtoPrimitive
        ),
        vestingEndTime = Option.when(vesting)(time(1).toInstant),
      )

    def mkStoreWith(
        rights: Seq[
          Contract[splice.amulet.FeaturedAppRight.ContractId, splice.amulet.FeaturedAppRight]
        ],
        locks: Seq[
          Contract[
            splice.governancelock.GovernanceLock.ContractId,
            splice.governancelock.GovernanceLock,
          ]
        ] = Seq.empty,
    ) =
      for {
        store <- mkStore()
        _ <- dummyDomain.create(dsoRules())(store.multiDomainAcsStore)
        _ <- MonadUtil.sequentialTraverse(rights)(dummyDomain.create(_)(store.multiDomainAcsStore))
        _ <- MonadUtil.sequentialTraverse(locks)(dummyDomain.create(_)(store.multiDomainAcsStore))
      } yield store

    "report providers whose summed locks are below their app kind's threshold" in {
      val basicUnder = userParty(1)
      val basicAt = userParty(2)
      val defaultKindUnder = userParty(3)
      val assetMovingUnder = userParty(4)
      val assetUnder = userParty(5)
      val assetOver = userParty(6)
      for {
        store <- mkStoreWith(
          rights = Seq(
            featuredAppRight(basicUnder, appKind = Some(splice.amulet.FeaturedAppKind.FAK_BASIC)),
            featuredAppRight(basicAt, appKind = Some(splice.amulet.FeaturedAppKind.FAK_BASIC)),
            featuredAppRight(defaultKindUnder),
            featuredAppRight(
              assetMovingUnder,
              appKind = Some(splice.amulet.FeaturedAppKind.FAK_ASSETMOVING),
            ),
            featuredAppRight(assetUnder, appKind = Some(splice.amulet.FeaturedAppKind.FAK_ASSET)),
            featuredAppRight(assetOver, appKind = Some(splice.amulet.FeaturedAppKind.FAK_ASSET)),
          ),
          locks = Seq(
            // Locks of one provider are summed
            faLock(basicUnder, BigDecimal(50)),
            faLock(basicUnder, BigDecimal(49.5)),
            faLock(basicAt, BigDecimal(60)),
            faLock(basicAt, BigDecimal(40)),
            faLock(defaultKindUnder, BigDecimal(99)),
            // Enough for a basic app, but not for an asset mover
            faLock(assetMovingUnder, BigDecimal(150)),
            faLock(assetUnder, BigDecimal(499)),
            faLock(assetOver, BigDecimal(600)),
          ),
        )
        result <- store.listFeaturedAppUnderlockStatusChanges(enforced)
      } yield {
        result should contain theSameElementsAs Seq(
          FeaturedAppUnderlockStatus(basicUnder, underlocked = true),
          FeaturedAppUnderlockStatus(defaultKindUnder, underlocked = true),
          FeaturedAppUnderlockStatus(assetMovingUnder, underlocked = true),
          FeaturedAppUnderlockStatus(assetUnder, underlocked = true),
        )
      }
    }

    "treat a provider without locks as underlocked" in {
      val provider = userParty(1)
      for {
        store <- mkStoreWith(rights = Seq(featuredAppRight(provider)))
        result <- store.listFeaturedAppUnderlockStatusChanges(enforced)
      } yield {
        result shouldBe Seq(FeaturedAppUnderlockStatus(provider, underlocked = true))
      }
    }

    "only count full featured app locks" in {
      val provider = userParty(1)
      for {
        store <- mkStoreWith(
          rights = Seq(featuredAppRight(provider)),
          locks = Seq(
            faLock(provider, BigDecimal(60)),
            faLock(provider, BigDecimal(1000), vesting = true),
            governanceLock(
              userParty(100),
              amount = BigDecimal(1000),
              kind = new splice.governancelock.governancelockkind.GLK_ProvisionalFeaturedApp(
                provider.toProtoPrimitive
              ),
            ),
          ),
        )
        result <- store.listFeaturedAppUnderlockStatusChanges(enforced)
      } yield {
        result shouldBe Seq(FeaturedAppUnderlockStatus(provider, underlocked = true))
      }
    }

    "report a suspended right whose provider is no longer underlocked" in {
      val recovered = userParty(1)
      val stillUnderlocked = userParty(2)
      for {
        store <- mkStoreWith(
          rights = Seq(
            featuredAppRight(recovered, underlockPermanentAt = suspendedAt),
            featuredAppRight(stillUnderlocked, underlockPermanentAt = suspendedAt),
          ),
          locks = Seq(
            faLock(recovered, BigDecimal(100)),
            faLock(stillUnderlocked, BigDecimal(10)),
          ),
        )
        result <- store.listFeaturedAppUnderlockStatusChanges(enforced)
      } yield {
        result shouldBe Seq(FeaturedAppUnderlockStatus(recovered, underlocked = false))
      }
    }

    "only lift suspensions while enforcement is disabled" in {
      val suspendedRecovered = userParty(1)
      val suspendedUnderlocked = userParty(2)
      val notSuspendedUnderlocked = userParty(3)
      val notSuspendedOver = userParty(4)
      for {
        store <- mkStoreWith(
          rights = Seq(
            featuredAppRight(suspendedRecovered, underlockPermanentAt = suspendedAt),
            featuredAppRight(suspendedUnderlocked, underlockPermanentAt = suspendedAt),
            featuredAppRight(notSuspendedUnderlocked),
            featuredAppRight(notSuspendedOver),
          ),
          locks = Seq(
            faLock(suspendedRecovered, BigDecimal(100)),
            faLock(suspendedUnderlocked, BigDecimal(10)),
            faLock(notSuspendedOver, BigDecimal(100)),
          ),
        )
        result <- store.listFeaturedAppUnderlockStatusChanges(
          enforced.copy(enforcementEnabled = false)
        )
      } yield {
        // A suspension stays until the provider locks enough, and no new suspension starts
        result shouldBe Seq(FeaturedAppUnderlockStatus(suspendedRecovered, underlocked = false))
      }
    }

    "treat duplicate rights like the right they merge into" in {
      // Merged right is suspended and an asset, so 300 is underlocked and already recorded
      val alreadySuspended = userParty(1)
      // Merged right is suspended and a basic app, so 300 is not underlocked
      val recovered = userParty(2)
      for {
        store <- mkStoreWith(
          rights = Seq(
            featuredAppRight(alreadySuspended),
            featuredAppRight(
              alreadySuspended,
              appKind = Some(splice.amulet.FeaturedAppKind.FAK_ASSET),
              underlockPermanentAt = suspendedAt,
            ),
            featuredAppRight(recovered),
            featuredAppRight(recovered, underlockPermanentAt = suspendedAt),
          ),
          locks = Seq(
            faLock(alreadySuspended, BigDecimal(300)),
            faLock(recovered, BigDecimal(300)),
          ),
        )
        result <- store.listFeaturedAppUnderlockStatusChanges(enforced)
      } yield {
        result shouldBe Seq(FeaturedAppUnderlockStatus(recovered, underlocked = false))
      }
    }

    "use the threshold of the highest app kind, not the highest threshold, for a provider with several rights" in {
      // The asset mover threshold is below the basic one, so the threshold of the highest
      // app kind differs from the highest threshold
      val config = enforced.copy(basicLockThreshold = BigDecimal(300))
      val basicAndAssetMoving = userParty(1)
      val basicOnly = userParty(2)
      for {
        store <- mkStoreWith(
          rights = Seq(
            featuredAppRight(basicAndAssetMoving),
            featuredAppRight(
              basicAndAssetMoving,
              appKind = Some(splice.amulet.FeaturedAppKind.FAK_ASSETMOVING),
            ),
            featuredAppRight(basicOnly),
          ),
          locks = Seq(
            faLock(basicAndAssetMoving, BigDecimal(250)),
            faLock(basicOnly, BigDecimal(250)),
          ),
        )
        result <- store.listFeaturedAppUnderlockStatusChanges(config)
      } yield {
        result shouldBe Seq(FeaturedAppUnderlockStatus(basicOnly, underlocked = true))
      }
    }

    "only consider the given provider" in {
      val provider = userParty(1)
      val otherProvider = userParty(2)
      for {
        store <- mkStoreWith(
          rights = Seq(featuredAppRight(provider), featuredAppRight(otherProvider))
        )
        result <- store.listFeaturedAppUnderlockStatusChanges(enforced, Some(provider))
      } yield {
        result shouldBe Seq(FeaturedAppUnderlockStatus(provider, underlocked = true))
      }
    }

    "skip providers with an instruction awaiting execution" in {
      val pending = userParty(1)
      val pendingExpired = userParty(2)
      val otherDsoPending = userParty(3)
      val noInstruction = userParty(4)
      for {
        store <- mkStoreWith(
          rights = Seq(pending, pendingExpired, otherDsoPending, noInstruction).map(
            featuredAppRight(_)
          )
        )
        _ <- MonadUtil.sequentialTraverse(
          Seq(
            featuredAppUnderlockInstruction(pending),
            // Expired instructions can still be executed
            featuredAppUnderlockInstruction(pendingExpired, expiresAt = time(0).toInstant),
            // Not ingested, so it does not count as pending
            featuredAppUnderlockInstruction(otherDsoPending, dso = userParty(99)),
          )
        )(dummyDomain.create(_)(store.multiDomainAcsStore))
        result <- store.listFeaturedAppUnderlockStatusChanges(enforced)
      } yield {
        result should contain theSameElementsAs Seq(
          FeaturedAppUnderlockStatus(otherDsoPending, underlocked = true),
          FeaturedAppUnderlockStatus(noInstruction, underlocked = true),
        )
      }
    }

    "apply the Daml defaults to an unset config" in {
      FeaturedAppUnderlockConfig.fromDsoRulesConfig(
        dsoRules().payload.config,
        CantonTimestamp.MaxValue,
      ) shouldBe FeaturedAppUnderlockConfig(
        enforcementEnabled = false,
        basicLockThreshold = BigDecimal(5_000_000),
        assetMovingLockThreshold = BigDecimal(5_000_000),
        assetLockThreshold = BigDecimal(25_000_000),
      )
    }

    "enable enforcement once the switch-over time has passed" in {
      val asOf = CantonTimestamp.Epoch.plusSeconds(1000)
      def enabledAt(switchOverTimes: Map[String, Instant]) = {
        val config = dsoRules(svOperationsSwitchOverTimes = switchOverTimes).payload.config
        FeaturedAppUnderlockConfig.fromDsoRulesConfig(config, asOf).enforcementEnabled
      }
      val key = SwitchOverTimes.EnableFeaturedAppUnderlockEnforcement
      enabledAt(Map(key -> asOf.minusSeconds(1).toInstant)) shouldBe true
      enabledAt(Map(key -> asOf.toInstant)) shouldBe true
      enabledAt(Map(key -> asOf.plusSeconds(1).toInstant)) shouldBe false
      enabledAt(
        Map(SwitchOverTimes.HideFeaturedAppRightFromProvider -> asOf.minusSeconds(1).toInstant)
      ) shouldBe false
    }
  }

  private def featuredAppConfigUpdateInstruction(
      provider: PartyId,
      expiresAt: Instant,
      dso: PartyId = dsoParty,
      contractId: String = nextCid(),
  ): Contract[
    splice.dso.instruction.FeaturedAppConfigUpdateInstruction.ContractId,
    splice.dso.instruction.FeaturedAppConfigUpdateInstruction,
  ] = {
    val emptyConfig = new splice.amulet.FeaturedAppConfig(
      Optional.empty(),
      Optional.empty(),
      Optional.empty(),
    )
    contract(
      identifier =
        splice.dso.instruction.FeaturedAppConfigUpdateInstruction.TEMPLATE_ID_WITH_PACKAGE_ID,
      contractId =
        new splice.dso.instruction.FeaturedAppConfigUpdateInstruction.ContractId(contractId),
      payload = new splice.dso.instruction.FeaturedAppConfigUpdateInstruction(
        dso.toProtoPrimitive,
        provider.toProtoPrimitive,
        new splice.amulet.FeaturedAppRight_UpdateConfig(emptyConfig, emptyConfig),
        expiresAt,
      ),
    )
  }

  "listExpiredFeaturedAppConfigUpdateInstruction" should {

    "return all expired instructions, whether or not their provider has a FeaturedAppRight, and exclude those of another DSO" in {
      val unfeaturedProvider = userParty(1)
      val featuredProvider = userParty(2)
      val unfeaturedInstruction =
        featuredAppConfigUpdateInstruction(unfeaturedProvider, time(2).toInstant)
      // Expiry is unconditional: having a right must not keep an instruction alive.
      val featuredInstruction =
        featuredAppConfigUpdateInstruction(featuredProvider, time(2).toInstant)
      // The 'dso' party differs from mkStore()'s, so this is never ingested and must not show up.
      val otherDsoInstruction =
        featuredAppConfigUpdateInstruction(
          unfeaturedProvider,
          time(2).toInstant,
          dso = userParty(4),
        )
      for {
        store <- mkStore()
        _ <- dummyDomain.create(featuredAppRight(featuredProvider))(store.multiDomainAcsStore)
        _ <- MonadUtil.sequentialTraverse(
          Seq(
            unfeaturedInstruction,
            featuredInstruction,
            otherDsoInstruction,
          )
        )(dummyDomain.create(_)(store.multiDomainAcsStore))
      } yield {
        def cidsAt(t: CantonTimestamp) = store
          .listExpiredFeaturedAppConfigUpdateInstruction(t, PageLimit.tryCreate(10))(
            TraceContext.empty
          )
          .futureValue
          .map(_.contract.contractId)

        // 'contract_expires_at < now' is strict: an instruction is not expired at its own expiresAt.
        cidsAt(time(2)) should be(empty)
        cidsAt(time(3)) should contain theSameElementsAs Seq(
          unfeaturedInstruction.contractId,
          featuredInstruction.contractId,
        )
      }
    }
  }

  "listFeaturedAppConfigUpdateInstructionSample" should {

    "return only instructions whose provider has a FeaturedAppRight, paired with that right" in {
      val featuredProvider = userParty(1)
      val unfeaturedProvider = userParty(2)
      val doublyFeaturedProvider = userParty(3)
      val featuredRight = featuredAppRight(featuredProvider)
      // Two rights for one provider: the instruction must still be returned only once.
      val doubleRights = Seq(
        featuredAppRight(doublyFeaturedProvider),
        featuredAppRight(doublyFeaturedProvider),
      )
      val featuredInstruction =
        featuredAppConfigUpdateInstruction(featuredProvider, time(2).toInstant)
      val unfeaturedInstruction =
        featuredAppConfigUpdateInstruction(unfeaturedProvider, time(2).toInstant)
      val doublyFeaturedInstruction =
        featuredAppConfigUpdateInstruction(doublyFeaturedProvider, time(2).toInstant)
      // The 'dso' party differs from mkStore()'s, so this is never ingested and must not show up.
      val otherDsoInstruction =
        featuredAppConfigUpdateInstruction(
          featuredProvider,
          time(2).toInstant,
          dso = userParty(4),
        )
      for {
        store <- mkStore()
        _ <- MonadUtil.sequentialTraverse(featuredRight +: doubleRights)(
          dummyDomain.create(_)(store.multiDomainAcsStore)
        )
        _ <- MonadUtil.sequentialTraverse(
          Seq(
            featuredInstruction,
            unfeaturedInstruction,
            doublyFeaturedInstruction,
            otherDsoInstruction,
          )
        )(dummyDomain.create(_)(store.multiDomainAcsStore))
        result <- store.listFeaturedAppConfigUpdateInstructionSample(PageLimit.tryCreate(10))(
          TraceContext.empty
        )
      } yield {
        val byInstruction: Seq[(String, String)] =
          result.map(r => r.instruction.contractId.contractId -> r.featuredAppRightCid.contractId)
        byInstruction.map(_._1) should contain theSameElementsAs Seq(
          featuredInstruction.contractId.contractId,
          doublyFeaturedInstruction.contractId.contractId,
        )
        byInstruction.toMap.get(featuredInstruction.contractId.contractId) shouldBe Some(
          featuredRight.contractId.contractId
        )
        doubleRights.map(_.contractId.contractId) should contain(
          byInstruction.toMap.apply(doublyFeaturedInstruction.contractId.contractId)
        )
      }
    }
  }

  private def revokeFeaturedAppRightInstruction(
      provider: PartyId,
      dso: PartyId = dsoParty,
  ): Contract[
    splice.dso.instruction.RevokeFeaturedAppRightInstruction.ContractId,
    splice.dso.instruction.RevokeFeaturedAppRightInstruction,
  ] =
    contract(
      identifier =
        splice.dso.instruction.RevokeFeaturedAppRightInstruction.TEMPLATE_ID_WITH_PACKAGE_ID,
      contractId =
        new splice.dso.instruction.RevokeFeaturedAppRightInstruction.ContractId(nextCid()),
      payload = new splice.dso.instruction.RevokeFeaturedAppRightInstruction(
        dso.toProtoPrimitive,
        provider.toProtoPrimitive,
        time(2).toInstant,
      ),
    )

  "listExpiredRevokeFeaturedAppRightInstruction" should {

    "return expired instructions of the store's DSO" in {
      val instruction = revokeFeaturedAppRightInstruction(userParty(1))
      val otherDsoInstruction = revokeFeaturedAppRightInstruction(userParty(1), dso = userParty(4))
      for {
        store <- mkStore()
        _ <- MonadUtil.sequentialTraverse(Seq(instruction, otherDsoInstruction))(
          dummyDomain.create(_)(store.multiDomainAcsStore)
        )
      } yield {
        def cidsAt(t: CantonTimestamp) = store
          .listExpiredRevokeFeaturedAppRightInstruction(t, PageLimit.tryCreate(10))(
            TraceContext.empty
          )
          .futureValue
          .map(_.contract.contractId)

        cidsAt(time(2)) should be(empty)
        cidsAt(time(3)) shouldBe Seq(instruction.contractId)
      }
    }
  }

  "listRevokeFeaturedAppRightInstructionSample" should {

    "return only instructions whose provider has a FeaturedAppRight, paired with that right" in {
      val featuredProvider = userParty(1)
      val doublyFeaturedProvider = userParty(3)
      val featuredRight = featuredAppRight(featuredProvider)
      val doubleRights = Seq(
        featuredAppRight(doublyFeaturedProvider),
        featuredAppRight(doublyFeaturedProvider),
      )
      val featuredInstruction = revokeFeaturedAppRightInstruction(featuredProvider)
      val unfeaturedInstruction = revokeFeaturedAppRightInstruction(userParty(2))
      val doublyFeaturedInstruction = revokeFeaturedAppRightInstruction(doublyFeaturedProvider)
      for {
        store <- mkStore()
        _ <- MonadUtil.sequentialTraverse(
          Seq(featuredRight) ++ doubleRights
        )(dummyDomain.create(_)(store.multiDomainAcsStore))
        _ <- MonadUtil.sequentialTraverse(
          Seq(featuredInstruction, unfeaturedInstruction, doublyFeaturedInstruction)
        )(dummyDomain.create(_)(store.multiDomainAcsStore))
        result <- store.listRevokeFeaturedAppRightInstructionSample(PageLimit.tryCreate(10))(
          TraceContext.empty
        )
      } yield {
        val rightByInstruction =
          result.map(r => r.instruction.contractId -> r.featuredAppRightCid).toMap
        result.map(_.instruction.contractId) should contain theSameElementsAs Seq(
          featuredInstruction.contractId,
          doublyFeaturedInstruction.contractId,
        )
        rightByInstruction(featuredInstruction.contractId) shouldBe featuredRight.contractId
        doubleRights.map(_.contractId) should contain(
          rightByInstruction(doublyFeaturedInstruction.contractId)
        )
      }
    }
  }

  "listVoteRequestsReadyToBeClosed" should {

    val votesAccept =
      (1 to 4).map(n =>
        new Vote(userParty(n).toProtoPrimitive, true, new Reason("", ""), Optional.empty())
      )
    val votesRefuse =
      (1 to 4).map(n =>
        new Vote(userParty(n).toProtoPrimitive, false, new Reason("", ""), Optional.empty())
      )
    val nowMinus2Hours = Instant.now.truncatedTo(ChronoUnit.MICROS).minusSeconds(7200)
    val nowMinus1Hour = Instant.now.truncatedTo(ChronoUnit.MICROS).minusSeconds(3600)
    val nowPlus1Hour = Instant.now.truncatedTo(ChronoUnit.MICROS).plusSeconds(3600)
    val nowPlus2Hours = Instant.now.truncatedTo(ChronoUnit.MICROS).plusSeconds(7200)

    "list only vote requests without `targetEffectiveAt` that are ready to be closed" in {
      val readyToBeClosed = Seq(
        // expiry reached
        voteRequest(requester = userParty(1), votes = votesAccept, expiry = nowMinus1Hour),
        voteRequest(requester = userParty(1), votes = votesRefuse, expiry = nowMinus1Hour),
        voteRequest(requester = userParty(2), votes = Seq.empty, expiry = nowMinus1Hour),
        // expiry not reached, but early closing
        voteRequest(requester = userParty(3), votes = votesAccept, expiry = nowPlus1Hour),
        voteRequest(requester = userParty(3), votes = votesRefuse, expiry = nowPlus1Hour),
      )
      val notReadyToBeClosed = Seq(
        voteRequest(requester = userParty(1), votes = Seq.empty, expiry = nowPlus1Hour)
      )
      val svs = Map(
        "sv1" -> new SvInfo("sv1", new Round(0L), 1L, "df"),
        "sv2" -> new SvInfo("sv2", new Round(0L), 1L, "df"),
        "sv3" -> new SvInfo("sv3", new Round(0L), 1L, "df"),
        "sv4" -> new SvInfo("sv4", new Round(0L), 1L, "df"),
      ).asJava
      for {
        store <- mkStore()
        _ <- dummyDomain.create(dsoRules(svs))(store.multiDomainAcsStore)
        _ <- dummyDomain.create(amuletRules())(store.multiDomainAcsStore)
        _ <- MonadUtil.sequentialTraverse(readyToBeClosed ++ notReadyToBeClosed)(
          dummyDomain.create(_)(store.multiDomainAcsStore)
        )
        result <- store.listVoteRequestsReadyToBeClosed(
          CantonTimestamp.now(),
          PageLimit.tryCreate(100),
        )(traceContext)
      } yield {
        val contracts = result.map(_.contract)
        contracts should contain theSameElementsAs readyToBeClosed
      }
    }

    "list only vote requests with `targetEffectiveAt` that are ready to be closed" in {
      val readyToBeClosed = Seq(
        // effectiveAt reached
        voteRequest(
          requester = userParty(1),
          votes = votesAccept,
          expiry = nowMinus2Hours,
          effectiveAt = Optional.of(nowMinus1Hour),
        ),
        voteRequest(
          requester = userParty(1),
          votes = votesRefuse,
          expiry = nowMinus2Hours,
          effectiveAt = Optional.of(nowMinus1Hour),
        ),
        voteRequest(
          requester = userParty(2),
          votes = Seq.empty,
          expiry = nowMinus2Hours,
          effectiveAt = Optional.of(nowMinus1Hour),
        ),
        // between expiration and effectiveAt
        voteRequest(
          requester = userParty(2),
          votes = Seq.empty,
          expiry = nowMinus1Hour,
          effectiveAt = Optional.of(nowPlus1Hour),
        ),
        // early closing only possible if super-majority refuse
        voteRequest(
          requester = userParty(2),
          votes = votesRefuse,
          expiry = nowMinus1Hour,
          effectiveAt = Optional.of(nowPlus1Hour),
        ),
        voteRequest(
          requester = userParty(1),
          votes = votesRefuse,
          expiry = nowPlus1Hour,
          effectiveAt = Optional.of(nowPlus2Hours),
        ),
      )
      val notReadyToBeClosed = Seq(
        // effectiveAt not reached
        voteRequest(
          requester = userParty(1),
          votes = votesAccept,
          expiry = nowPlus1Hour,
          effectiveAt = Optional.of(nowPlus2Hours),
        ),
        voteRequest(
          requester = userParty(2),
          votes = Seq.empty,
          expiry = nowPlus1Hour,
          effectiveAt = Optional.of(nowPlus2Hours),
        ),
        // between expiration and effectiveAt
        voteRequest(
          requester = userParty(2),
          votes = votesAccept,
          expiry = nowMinus1Hour,
          effectiveAt = Optional.of(nowPlus1Hour),
        ),
      )
      val svs = Map(
        "sv1" -> new SvInfo("sv1", new Round(0L), 1L, "df"),
        "sv2" -> new SvInfo("sv2", new Round(0L), 1L, "df"),
        "sv3" -> new SvInfo("sv3", new Round(0L), 1L, "df"),
        "sv4" -> new SvInfo("sv4", new Round(0L), 1L, "df"),
      ).asJava
      for {
        store <- mkStore()
        _ <- dummyDomain.create(dsoRules(svs))(store.multiDomainAcsStore)
        _ <- dummyDomain.create(amuletRules())(store.multiDomainAcsStore)
        _ <- MonadUtil.sequentialTraverse(readyToBeClosed ++ notReadyToBeClosed)(
          dummyDomain.create(_)(store.multiDomainAcsStore)
        )
        result <- store.listVoteRequestsReadyToBeClosed(
          CantonTimestamp.now(),
          PageLimit.tryCreate(100),
        )(traceContext)
      } yield {
        val contracts = result.map(_.contract)
        contracts should contain theSameElementsAs readyToBeClosed
      }
    }

  }

  "listExpiredVoteRequests" should {

    "return all vote requests that are expired as of now" in {
      val expired = (1 to 3).map(n =>
        voteRequest(
          requester = userParty(n),
          votes = Seq.empty,
          expiry = Instant.now.truncatedTo(ChronoUnit.MICROS).minusSeconds(n.toLong * 3600),
        )
      )
      val notExpired =
        (4 to 6).map(n => voteRequest(requester = userParty(n), votes = Seq.empty))
      for {
        store <- mkStore()
        _ <- MonadUtil.sequentialTraverse(expired ++ notExpired)(
          dummyDomain.create(_)(store.multiDomainAcsStore)
        )
        result <- store.listExpiredVoteRequests()(
          CantonTimestamp.now(),
          PageLimit.tryCreate(100),
        )(traceContext)
      } yield {
        val contracts = result.map(_.contract)
        contracts should contain theSameElementsAs expired
      }
    }
  }

  "listVotesByVoteRequests" should {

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

  "featuredAppActivityMarkerCountAboveOrEqualTo" should {

    "compute the right values" in {
      val markers =
        (1 to 3).map(n =>
          appActivityMarker(
            provider = providerParty(n)
          )
        ) ++ (1 to 3).map(n =>
          appActivityMarker(
            provider = providerParty(n),
            beneficiary = Some(providerParty(1)),
          )
        )
      val thresholds = Seq.range(0, 5)
      for {
        store <- mkStore()
        _ <- MonadUtil.sequentialTraverse(markers)(
          dummyDomain.create(_)(store.multiDomainAcsStore)
        )
        results <- MonadUtil.sequentialTraverse(thresholds)(threshold =>
          store
            .featuredAppActivityMarkerCountAboveOrEqualTo(threshold)
            .map(result => (threshold, result))
        )
        resultsNoProvider1 <- MonadUtil.sequentialTraverse(thresholds)(threshold =>
          store
            .featuredAppActivityMarkerCountAboveOrEqualTo(
              threshold,
              Some(new InMemoryUnavailablePartiesStore(Set(providerParty(1)))),
            )
            .map(result => (threshold, result))
        )
        resultsNoProvider2 <- MonadUtil.sequentialTraverse(thresholds)(threshold =>
          store
            .featuredAppActivityMarkerCountAboveOrEqualTo(
              threshold,
              Some(new InMemoryUnavailablePartiesStore(Set(providerParty(2)))),
            )
            .map(result => (threshold, result))
        )
        resultsNoProvider1And2 <- MonadUtil.sequentialTraverse(thresholds)(threshold =>
          store
            .featuredAppActivityMarkerCountAboveOrEqualTo(
              threshold,
              Some(new InMemoryUnavailablePartiesStore(Set(providerParty(1), providerParty(2)))),
            )
            .map(result => (threshold, result))
        )
      } yield {
        forAll(results) { case (threshold, result) =>
          result shouldBe (threshold <= markers.size)
        }
        forAll(resultsNoProvider1) { case (threshold, result) =>
          result shouldBe (threshold <= 2)
        }
        forAll(resultsNoProvider2) { case (threshold, result) =>
          result shouldBe (threshold <= 5)
        }
        forAll(resultsNoProvider1And2) { case (threshold, result) =>
          result shouldBe (threshold <= 1)
        }
      }
    }
  }

  "listFeaturedAppActivityMarkersByContractIdHash" should {

    val markers =
      (1 to 10).map(n =>
        appActivityMarker(
          provider = providerParty(n)
        )
      ) ++
        (1 to 10).map(n =>
          appActivityMarker(
            provider = providerParty(n),
            beneficiary = Some(providerParty(1)),
          )
        )

    "fetch all contracts with complete bounds" in {
      for {
        store <- mkStore()
        _ <- MonadUtil.sequentialTraverse(markers)(
          dummyDomain.create(_)(store.multiDomainAcsStore)
        )
        results1 <- store
          .listFeaturedAppActivityMarkersByContractIdHash(
            Int.MinValue,
            0,
            20,
          )
          .map(_.map(_.contractId))
        results2 <- store
          .listFeaturedAppActivityMarkersByContractIdHash(
            1,
            Int.MaxValue,
            20,
          )
          .map(_.map(_.contractId))
      } yield {
        // Only comparing contract-ids to avoid compare-by-reference shenanigans
        val set1: Set[ContractId[?]] = results1.toSet
        val set2: Set[ContractId[?]] = results2.toSet
        set1.union(set2) shouldBe markers.map(_.contractId).toSet
        set1.intersect(set2) shouldBe empty
      }
    }

    "fetch all contracts for non-ignored parties" in {
      for {
        store <- mkStore()
        _ <- MonadUtil.sequentialTraverse(markers)(
          dummyDomain.create(_)(store.multiDomainAcsStore)
        )
        resultsNoProvider1 <- store
          .listFeaturedAppActivityMarkersByContractIdHash(
            Int.MinValue,
            Int.MaxValue,
            20,
            Some(new InMemoryUnavailablePartiesStore(Set(providerParty(1)))),
          )
          .map(_.map(_.contractId))
        resultsNoProvider2 <- store
          .listFeaturedAppActivityMarkersByContractIdHash(
            Int.MinValue,
            Int.MaxValue,
            20,
            Some(new InMemoryUnavailablePartiesStore(Set(providerParty(2)))),
          )
          .map(_.map(_.contractId))
        resultsNoProvider1And2 <- store
          .listFeaturedAppActivityMarkersByContractIdHash(
            Int.MinValue,
            Int.MaxValue,
            20,
            Some(new InMemoryUnavailablePartiesStore(Set(providerParty(1), providerParty(2)))),
          )
          .map(_.map(_.contractId))
      } yield {
        def filteredMarkers(parties: Set[PartyId]) =
          markers.filter(m =>
            !parties.contains(PartyId.tryFromProtoPrimitive(m.payload.provider)) && !parties
              .contains(PartyId.tryFromProtoPrimitive(m.payload.beneficiary))
          )
        resultsNoProvider1.toSet shouldBe filteredMarkers(Set(providerParty(1)))
          .map(_.contractId)
          .toSet
        resultsNoProvider2.toSet shouldBe filteredMarkers(Set(providerParty(2)))
          .map(_.contractId)
          .toSet
        resultsNoProvider1And2.toSet shouldBe filteredMarkers(
          Set(providerParty(1), providerParty(2))
        ).map(_.contractId).toSet
      }
    }

    "properly limit the number of retrieved contracts" in {
      for {
        store <- mkStore()
        _ <- MonadUtil.sequentialTraverse(markers)(
          dummyDomain.create(_)(store.multiDomainAcsStore)
        )
        limitedResults <- store.listFeaturedAppActivityMarkersByContractIdHash(
          Int.MinValue,
          Int.MaxValue,
          2,
        )
      } yield {
        limitedResults should have(size(2))
      }
    }
  }

  "lookupVoteRequestByThisSvAndActionWithOffset" should {

    "find the vote request done by this SV and with the passed action" in {
      val goodAction = addUser666Action
      val goodVoteRequest =
        voteRequest(
          action = goodAction,
          requester = storeSvParty,
          votes = Seq.empty,
        )
      val doneByAnotherSV =
        voteRequest(
          action = goodAction,
          requester = providerParty(1234),
          votes = Seq.empty,
        )
      val differentAction =
        voteRequest(
          action = addUser667Action,
          requester = storeSvParty,
          votes = Seq.empty,
        )
      for {
        store <- mkStore()
        _ <- dummyDomain.create(doneByAnotherSV)(store.multiDomainAcsStore)
        _ <- dummyDomain.create(differentAction)(store.multiDomainAcsStore)
        _ <- dummyDomain.create(goodVoteRequest)(store.multiDomainAcsStore)
        result <- store.lookupVoteRequestByThisSvAndActionWithOffset(goodAction)
      } yield {
        result.value should be(Some(goodVoteRequest))
      }
    }

  }

  "lookupVoteByThisSvAndVoteRequestWithOffset" should {

    "find the vote by vote request done by this SV" in {
      val goodVote =
        new Vote(storeSvParty.toProtoPrimitive, true, new Reason("", ""), Optional.empty())
      val goodRequest = voteRequest(
        requester = storeSvParty,
        votes = Seq(goodVote),
      )
      val badRequest = voteRequest(
        requester = providerParty(1234),
        votes = Seq(goodVote),
      )
      for {
        store <- mkStore()
        _ <- dummyDomain.create(goodRequest)(store.multiDomainAcsStore)
        _ <- dummyDomain.create(badRequest)(store.multiDomainAcsStore)
        result <- store.lookupVoteByThisSvAndVoteRequestWithOffset(goodRequest.contractId)
      } yield {
        result.value should be(Some(goodVote))
      }
    }
  }

  "lookupAmuletConversionRateFeed" in {
    val publisher1 = providerParty(1)
    val publisher2 = providerParty(2)
    def conversionRateFeed(publisher: PartyId, rate: BigDecimal) = {
      val payload =
        new amuletconversionratefeed.AmuletConversionRateFeed(
          publisher.toProtoPrimitive,
          dsoParty.toProtoPrimitive,
          java.util.Optional.empty(),
          rate.bigDecimal.setScale(10),
        )
      contract(
        amuletconversionratefeed.AmuletConversionRateFeed.TEMPLATE_ID_WITH_PACKAGE_ID,
        new amuletconversionratefeed.AmuletConversionRateFeed.ContractId(nextCid()),
        payload,
      )
    }
    val publisher1Feed1 = conversionRateFeed(publisher1, BigDecimal(42.0))
    val publisher2Feed1 = conversionRateFeed(publisher2, BigDecimal(23.0))
    val publisher1Feed2 = conversionRateFeed(publisher1, BigDecimal(23.0))
    for {
      store <- mkStore()
      _ <- dummyDomain.create(publisher1Feed1)(
        store.multiDomainAcsStore
      )
      result <- store.lookupAmuletConversionRateFeed(publisher1)
      _ = result shouldBe Some(publisher1Feed1)
      result <- store.lookupAmuletConversionRateFeed(publisher2)
      _ = result shouldBe None
      _ <- dummyDomain.create(publisher2Feed1)(
        store.multiDomainAcsStore
      )
      result <- store.lookupAmuletConversionRateFeed(publisher2)
      _ = result shouldBe Some(publisher2Feed1)
      _ <- dummyDomain.create(publisher1Feed2)(
        store.multiDomainAcsStore
      )
      result <- store.lookupAmuletConversionRateFeed(publisher1)
      _ = result shouldBe Some(publisher1Feed2)
    } yield succeed
  }

  override protected def cleanDb(
      storage: DbStorage
  )(implicit traceContext: TraceContext): FutureUnlessShutdown[?] = resetAllAppTables(storage)
}
