// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.sv.automation.singlesv

import com.daml.ledger.javaapi.data.Command
import com.daml.metrics.api.noop.NoOpMetricsFactory
import com.digitalasset.canton.concurrent.FutureSupervisor
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.logging.SuppressionRule
import com.digitalasset.canton.time.SimClock
import com.digitalasset.canton.topology.PartyId
import com.digitalasset.canton.topology.admin.grpc.TopologyStoreId
import com.digitalasset.canton.topology.store.TimeQuery
import com.digitalasset.canton.topology.transaction.TopologyChangeOp
import org.lfdecentralizedtrust.splice.automation.{
  TaskFailed,
  TaskNoop,
  TaskOutcome,
  TaskSuccess,
  TriggerContext,
  TriggerEnabledSynchronization,
}
import org.lfdecentralizedtrust.splice.codegen.java.da.time.types.RelTime
import org.lfdecentralizedtrust.splice.codegen.java.splice.cometbft.CometBftConfigLimits
import org.lfdecentralizedtrust.splice.codegen.java.splice.dso.decentralizedsynchronizer.{
  DsoDecentralizedSynchronizerConfig,
  SynchronizerNodeConfigLimits,
}
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.{
  DsoRules,
  DsoRulesConfig,
  OffboardedSvInfo,
  SvInfo,
}
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.votedelegation.VoteDelegation
import org.lfdecentralizedtrust.splice.codegen.java.splice.types.Round
import org.lfdecentralizedtrust.splice.config.AutomationConfig
import org.lfdecentralizedtrust.splice.environment.{
  PackageVersionSupport,
  ParticipantAdminConnection,
  RecordingLedgerConnection,
  RetryProvider,
}
import org.lfdecentralizedtrust.splice.environment.PackageVersionSupport.FeatureSupport
import org.lfdecentralizedtrust.splice.environment.TopologyAdminConnection.TopologyTransactionType
import org.lfdecentralizedtrust.splice.store.{Limit, StoreTestBase}
import org.lfdecentralizedtrust.splice.store.MultiDomainAcsStore.{ContractState, QueryResult}
import org.lfdecentralizedtrust.splice.sv.automation.singlesv.ReconcileVoteDelegationTrigger.{
  Delegation,
  Plan,
  isOffboarded,
  plan,
  validateVoterParty,
}
import org.lfdecentralizedtrust.splice.sv.store.{SvDsoStore, SvStore, SvSvStore}
import org.lfdecentralizedtrust.splice.util.ContractWithState
import org.slf4j.event.Level

import java.time.Instant
import java.util.{Collections, Optional}
import scala.concurrent.Future
import scala.jdk.CollectionConverters.*

class ReconcileVoteDelegationTriggerTest extends StoreTestBase {

  private val svParty = providerParty(1)
  private val otherSvParty = providerParty(2)
  private val voterA = userParty(1)
  private val voterB = userParty(2)

  private def delegation(
      voter: PartyId,
      createdAtSeconds: Long,
      sv: PartyId = svParty,
      dso: PartyId = dsoParty,
  ): Delegation =
    contract(
      VoteDelegation.TEMPLATE_ID_WITH_PACKAGE_ID,
      new VoteDelegation.ContractId(nextCid()),
      new VoteDelegation(dso.toProtoPrimitive, sv.toProtoPrimitive, voter.toProtoPrimitive),
    ).copy(createdAt = Instant.ofEpochSecond(createdAtSeconds))

  private def archive(delegation: Delegation): Seq[Command] =
    delegation.contractId.exerciseArchive().commands().asScala.toSeq

  private def create(voter: PartyId): Seq[Command] =
    delegation(voter, 0).payload.create().commands().asScala.toSeq

  /** Runs the trigger of the SV once.
    *
    * @param canUsePackage the parties that can use splice-dso-governance 0.1.33. None of the others is
    *                      hosted on a participant.
    */
  private class TriggerRun(
      voterParty: Option[PartyId],
      delegations: Seq[Delegation],
      canUsePackage: Set[PartyId],
      svOffboarded: Boolean = false,
  ) {
    private val svStore = mock[SvSvStore]
    when(svStore.key).thenReturn(SvStore.Key(svParty, dsoParty))
    when(svStore.listVoteDelegationsWithOffset(any[Limit])(anyTraceContext))
      .thenReturn(Future.successful(QueryResult(1L, delegations)))

    private val dsoStore = mock[SvDsoStore]
    when(dsoStore.lookupDsoRulesWithState()(anyTraceContext)).thenReturn(
      Future.successful(
        Some(
          ContractWithState(
            contract(
              DsoRules.TEMPLATE_ID_WITH_PACKAGE_ID,
              new DsoRules.ContractId(nextCid()),
              if (svOffboarded)
                dsoRules(svs = Seq(otherSvParty -> "other"), offboardedSvs = Seq(svParty -> "sv"))
              else dsoRules(svs = Seq(svParty -> "sv", otherSvParty -> "other")),
            ),
            ContractState.Assigned(dummyDomain),
          )
        )
      )
    )

    private val packageVersionSupport = mock[PackageVersionSupport]
    when(
      packageVersionSupport.supportsVoteDelegation(any[Seq[PartyId]], any[CantonTimestamp])(
        anyTraceContext
      )
    ).thenAnswer { (parties: Seq[PartyId]) =>
      Future.successful(FeatureSupport(parties.forall(canUsePackage.contains), Seq.empty))
    }

    private val participantAdminConnection = mock[ParticipantAdminConnection]
    when(
      participantAdminConnection.listPartyToParticipant(
        any[Option[TopologyStoreId]],
        any[Option[TopologyChangeOp]],
        any[String],
        any[String],
        any[TimeQuery],
        any[TopologyTransactionType],
      )(anyTraceContext)
    ).thenReturn(Future.successful(Seq.empty))

    private val clock = new SimClock(loggerFactory = loggerFactory)
    private val retryProvider =
      RetryProvider(loggerFactory, timeouts, FutureSupervisor.Noop, NoOpMetricsFactory)
    private val ledger = new RecordingLedgerConnection(clock, retryProvider, loggerFactory)

    private val trigger = new ReconcileVoteDelegationTrigger(
      TriggerContext(
        AutomationConfig(),
        clock,
        clock,
        TriggerEnabledSynchronization.Noop,
        retryProvider,
        loggerFactory,
        NoOpMetricsFactory,
      ),
      svStore,
      dsoStore,
      ledger.connection,
      participantAdminConnection,
      packageVersionSupport,
      dummyDomain,
      voterParty,
    )(parallelExecutionContext, implicitly, implicitly)

    val outcome: Option[TaskOutcome] = trigger.runOnceWithTaskOutcome().futureValue

    /** The commands of each submission. */
    val submitted: Seq[Seq[Command]] = ledger.submitted
  }

  "the trigger" should {
    "replace the delegation to an earlier voter party in one transaction" in {
      val toA = delegation(voterA, 1)
      val run = new TriggerRun(
        voterParty = Some(voterB),
        delegations = Seq(toA),
        canUsePackage = Set(dsoParty, svParty, voterA, voterB),
      )
      run.outcome should matchPattern { case Some(_: TaskSuccess) => }
      run.submitted shouldBe Seq(archive(toA) ++ create(voterB))
    }

    "archive the delegation to an earlier voter party although it cannot create the new one yet" in {
      val toA = delegation(voterA, 1)
      val run = loggerFactory.assertLogs(
        new TriggerRun(
          voterParty = Some(voterB),
          delegations = Seq(toA),
          canUsePackage = Set(dsoParty, svParty, voterA),
        ),
        _.warningMessage should (include(
          s"cannot create a delegation to voter party ${voterB.toProtoPrimitive}: the party is not hosted"
        ) and include(s"archived delegation ${toA.contractId.contractId}")),
      )
      run.outcome should matchPattern { case Some(_: TaskFailed) => }
      run.submitted shouldBe Seq(archive(toA))
    }

    "report a delegation that it cannot archive yet, and submit nothing" in {
      val toA = delegation(voterA, 1)
      val run = loggerFactory.assertLogs(
        new TriggerRun(
          voterParty = None,
          delegations = Seq(toA),
          canUsePackage = Set(dsoParty, svParty),
        ),
        _.warningMessage should include(s"cannot archive delegation ${toA.contractId.contractId}"),
      )
      run.outcome should matchPattern { case Some(_: TaskFailed) => }
      run.submitted shouldBe empty
    }

    "report a rejected voter party on every run, and keep no delegation" in {
      def submittedWith(delegations: Seq[Delegation]) = {
        val run = loggerFactory.assertLogs(
          new TriggerRun(
            voterParty = Some(svParty),
            delegations = delegations,
            canUsePackage = Set(dsoParty, svParty, voterA),
          ),
          _.warningMessage should include("ignoring the configured voter party"),
        )
        run.outcome should matchPattern { case Some(_: TaskFailed) => }
        run.submitted
      }
      val toA = delegation(voterA, 1)
      submittedWith(Seq(toA)) shouldBe Seq(archive(toA))
      submittedWith(Seq.empty) shouldBe empty
    }

    "wait without a warning until the DSO has adopted the package" in {
      val run = loggerFactory.assertLogsSeq(SuppressionRule.LevelAndAbove(Level.WARN))(
        new TriggerRun(
          voterParty = Some(voterA),
          delegations = Seq.empty,
          canUsePackage = Set(svParty, voterA),
        ),
        _ shouldBe empty,
      )
      run.outcome shouldBe Some(TaskNoop)
      run.submitted shouldBe empty
    }

    "archive every delegation of an offboarded SV, also the one to the configured voter party" in {
      val toA = delegation(voterA, 1)
      val toB = delegation(voterB, 2)
      val run = new TriggerRun(
        voterParty = Some(voterA),
        delegations = Seq(toA, toB),
        canUsePackage = Set(dsoParty, svParty, voterA, voterB),
        svOffboarded = true,
      )
      run.outcome should matchPattern { case Some(_: TaskSuccess) => }
      run.submitted shouldBe Seq(archive(toA) ++ archive(toB))
    }

    "not create a delegation for an offboarded SV" in {
      def runFor(svOffboarded: Boolean) = new TriggerRun(
        voterParty = Some(voterA),
        delegations = Seq.empty,
        canUsePackage = Set(dsoParty, svParty, voterA),
        svOffboarded = svOffboarded,
      )
      runFor(svOffboarded = false).submitted shouldBe Seq(create(voterA))
      val run = runFor(svOffboarded = true)
      run.outcome shouldBe None
      run.submitted shouldBe empty
    }
  }

  "validateVoterParty" should {
    "accept no voter party" in {
      validateVoterParty(None, svParty, dsoParty) shouldBe Right(None)
    }

    "accept a party other than the SV party and the DSO party, including another SV's party" in {
      validateVoterParty(Some(voterA), svParty, dsoParty) shouldBe Right(Some(voterA))
      validateVoterParty(Some(otherSvParty), svParty, dsoParty) shouldBe Right(Some(otherSvParty))
    }

    "reject the SV party" in {
      validateVoterParty(Some(svParty), svParty, dsoParty).left.value should include(
        "the SV party itself"
      )
    }

    "reject the DSO party" in {
      validateVoterParty(Some(dsoParty), svParty, dsoParty).left.value should include(
        "the DSO party"
      )
    }
  }

  "plan" should {
    "create a delegation to the voter party if there is none" in {
      plan(Some(voterA), svParty, dsoParty, Seq.empty) shouldBe Plan(Seq.empty, Some(voterA))
    }

    "keep the delegation to the voter party" in {
      val toA = delegation(voterA, 1)
      plan(Some(voterA), svParty, dsoParty, Seq(toA)) shouldBe Plan(Seq.empty, None)
    }

    "replace the delegation to an earlier voter party" in {
      val toA = delegation(voterA, 1)
      plan(Some(voterB), svParty, dsoParty, Seq(toA)) shouldBe Plan(Seq(toA), Some(voterB))
    }

    "keep the oldest delegation to the voter party and archive all others" in {
      val newerToA = delegation(voterA, 2)
      val olderToA = delegation(voterA, 1)
      val toB = delegation(voterB, 0)
      plan(Some(voterA), svParty, dsoParty, Seq(newerToA, olderToA, toB)) shouldBe Plan(
        Seq(newerToA, toB),
        None,
      )
    }

    "archive every delegation of the SV if no voter party is set" in {
      val delegations = Seq(delegation(voterA, 1), delegation(voterA, 2), delegation(voterB, 3))
      plan(None, svParty, dsoParty, delegations) shouldBe Plan(delegations, None)
    }

    "replace a delegation that names another DSO party" in {
      val withOtherDso = delegation(voterA, 1, dso = mkPartyId("other-dso"))
      plan(Some(voterA), svParty, dsoParty, Seq(withOtherDso)) shouldBe Plan(
        Seq(withOtherDso),
        Some(voterA),
      )
    }

    "leave the delegations of other SVs alone, also if they are to the same voter party" in {
      val otherSvToA = delegation(voterA, 0, sv = otherSvParty)
      val toA = delegation(voterA, 1)
      plan(Some(voterA), svParty, dsoParty, Seq(otherSvToA, toA)) shouldBe Plan(Seq.empty, None)
      plan(None, svParty, dsoParty, Seq(otherSvToA, toA)) shouldBe Plan(Seq(toA), None)
    }
  }

  "isOffboarded" should {
    "be false for an SV" in {
      isOffboarded(
        svParty,
        dsoRules(svs = Seq(svParty -> "sv", otherSvParty -> "other")),
      ) shouldBe false
    }

    "be false for a party that has not been onboarded yet" in {
      isOffboarded(svParty, dsoRules(svs = Seq(otherSvParty -> "other"))) shouldBe false
    }

    "be true for an offboarded SV" in {
      isOffboarded(
        svParty,
        dsoRules(svs = Seq(otherSvParty -> "other"), offboardedSvs = Seq(svParty -> "sv")),
      ) shouldBe true
    }

    "be false for an SV that is listed as offboarded as well" in {
      isOffboarded(
        svParty,
        dsoRules(
          svs = Seq(svParty -> "sv", otherSvParty -> "other"),
          offboardedSvs = Seq(svParty -> "sv"),
        ),
      ) shouldBe false
    }

    "be false for the new party of an SV onboarded again under the same name" in {
      val newSvParty = providerParty(3)
      val rules = dsoRules(
        svs = Seq(newSvParty -> "sv", otherSvParty -> "other"),
        offboardedSvs = Seq(svParty -> "sv"),
      )
      isOffboarded(svParty, rules) shouldBe true
      isOffboarded(newSvParty, rules) shouldBe false
    }
  }

  private def dsoRules(
      svs: Seq[(PartyId, String)],
      offboardedSvs: Seq[(PartyId, String)] = Seq.empty,
  ): DsoRules = {
    val participantId = "PAR::participant::namespace"
    val synchronizerId = "synchronizer::namespace"
    new DsoRules(
      dsoParty.toProtoPrimitive,
      1L,
      svs
        .map { case (sv, name) =>
          sv.toProtoPrimitive -> new SvInfo(name, new Round(0L), 1L, participantId)
        }
        .toMap
        .asJava,
      offboardedSvs
        .map { case (sv, name) =>
          sv.toProtoPrimitive -> new OffboardedSvInfo(name, participantId)
        }
        .toMap
        .asJava,
      otherSvParty.toProtoPrimitive,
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
          synchronizerId,
          synchronizerId,
        ),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
      ),
      Collections.emptyMap(),
      true,
    )
  }
}
