// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.integration.tests

import com.digitalasset.canton.config.CantonRequireTypes.InstanceName
import com.digitalasset.canton.logging.SuppressionRule
import com.digitalasset.canton.topology.PartyId
import com.digitalasset.canton.topology.admin.grpc.TopologyStoreId
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.DsoRules_OffboardSv
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.actionrequiringconfirmation.ARC_DsoRules
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.dsorules_actionrequiringconfirmation.SRARC_OffboardSv
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.votedelegation.VoteDelegation
import org.lfdecentralizedtrust.splice.config.{ConfigTransforms, SpliceConfig}
import org.lfdecentralizedtrust.splice.environment.DarResources
import org.lfdecentralizedtrust.splice.integration.{EnvironmentDefinition, InitialPackageVersions}
import org.lfdecentralizedtrust.splice.integration.tests.SpliceTests.{
  IntegrationTest,
  SpliceTestConsoleEnvironment,
}
import org.lfdecentralizedtrust.splice.sv.automation.singlesv.SvNamespaceMembershipTrigger
import org.lfdecentralizedtrust.splice.sv.automation.singlesv.offboarding.SvOffboardingPartyToParticipantProposalTrigger
import org.slf4j.event.Level

import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*
import scala.util.Random

/** The SV app keeps the delegation of its SV's votes as its `voter-party` config says.
  *
  * The config is only read at startup, so the test restarts sv4 under instances that differ from it
  * in their voter party only. The voter parties are hosted on bob's validator node.
  */
@org.lfdecentralizedtrust.splice.util.scalatesttags.SpliceDsoGovernance_0_1_33
class VoteDelegationIntegrationTest extends IntegrationTest {

  // The suffix keeps the voter parties fresh on a Canton instance shared with earlier runs.
  private val voterPartySuffix = Random.alphanumeric.take(8).mkString.toLowerCase
  protected val voterAHint = s"vote-delegation-voter-a-$voterPartySuffix"
  protected val voterBHint = s"vote-delegation-voter-b-$voterPartySuffix"

  // sv4 with voter party A or B; sv4 itself has none
  protected val sv4WithVoterA = "sv4VoterALocal"
  protected val sv4WithVoterB = "sv4VoterBLocal"

  private val dsoGovernanceDarPath =
    s"daml/dars/splice-dso-governance-${InitialPackageVersions.initialPackageVersion(DarResources.dsoGovernance)}.dar"

  override def environmentDefinition: SpliceEnvironmentDefinition =
    EnvironmentDefinition
      .simpleTopology4Svs(this.getClass.getSimpleName)
      .addConfigTransforms((_, config) => {
        val sv4 = config.svApps(InstanceName.tryCreate("sv4"))
        config.copy(
          svApps = config.svApps +
            (InstanceName.tryCreate(sv4WithVoterA) ->
              sv4.copy(voterParty = Some(partyOnBob(config, voterAHint)))) +
            (InstanceName.tryCreate(sv4WithVoterB) ->
              sv4.copy(voterParty = Some(partyOnBob(config, voterBHint))))
        )
      })
      // The instances with a voter party share sv4's database and participant, so they must not run at
      // the same time as sv4.
      .withManualStart

  // The SV app creates and archives delegations directly, not through a choice of another contract.
  override protected lazy val sanityChecksIgnoredRootCreates = Seq(
    VoteDelegation.TEMPLATE_ID_WITH_PACKAGE_ID
  )
  override protected lazy val sanityChecksIgnoredRootExercises = Seq(
    (VoteDelegation.TEMPLATE_ID_WITH_PACKAGE_ID, "Archive")
  )

  "the SV app keeps the delegation of its votes as configured" in { implicit env =>
    initDso(includeLocal = false)
    startAllSync(bobValidatorBackend)
    val sv4Party = sv4Backend.getDsoInfo().svParty
    val voterA = partyOnBob(env.environment.config, voterAHint)
    val voterB = partyOnBob(env.environment.config, voterBHint)

    clue("Without a voter party, sv4 keeps no delegation") {
      eventually() {
        voterPartiesOfDelegations(sv4Party) shouldBe empty
      }
    }

    clue("Bob's validator node has not vetted splice-dso-governance") {
      // Validator nodes do not vet it on their own, but an earlier run of this suite on the same
      // Canton instance may have.
      unvetDsoGovernanceOnBob()
    }

    clue("sv4 delegates its votes to voter party A once A is hosted and can use the package") {
      loggerFactory.assertLogsSeq(
        SuppressionRule.LoggerNameContains("ReconcileVoteDelegationTrigger") &&
          SuppressionRule.LevelAndAbove(Level.WARN)
      )(
        {
          sv4Backend.stop()
          svb(sv4WithVoterA).startSync()
          clue("sv4 warns that voter party A is not hosted") {
            eventually(timeUntilSuccess = 1.minute) {
              warnedAbout(voterA, "the party is not hosted on any participant") shouldBe true
            }
          }
          actAndCheck(timeUntilSuccess = 1.minute)(
            "Allocate voter party A on bob's validator node",
            allocatePartyOnBob(voterAHint),
          )(
            "sv4 warns that bob's participant has not vetted splice-dso-governance",
            _ =>
              warnedAbout(
                voterA,
                s"its participants ${bobValidatorBackend.participantClient.id.toProtoPrimitive} have not vetted splice-dso-governance",
              ) shouldBe true,
          )
          actAndCheck(timeUntilSuccess = 1.minute)(
            "Bob's validator operator uploads the splice-dso-governance DAR",
            bobValidatorBackend.participantClient.upload_dar_unless_exists(dsoGovernanceDarPath),
          )(
            "sv4 delegates its votes to voter party A",
            _ => voterPartiesOfDelegations(sv4Party) shouldBe Seq(voterA),
          )
        },
        entries => forAll(entries)(_.message should include(voterA.toProtoPrimitive)),
      )
    }

    clue("Changing the voter party replaces the delegation") {
      allocatePartyOnBob(voterBHint)
      eventually() {
        // so that sv4 does not warn that B is not hosted
        sv4Backend.participantClientWithAdminToken.topology.party_to_participant_mappings
          .list(
            synchronizerId = decentralizedSynchronizerId,
            filterParty = voterB.filterString,
          ) should not be empty
      }
      actAndCheck(timeUntilSuccess = 1.minute)(
        "Restart sv4 with voter party B", {
          svb(sv4WithVoterA).stop()
          svb(sv4WithVoterB).startSync()
        },
      )(
        "sv4 delegates its votes to voter party B instead of A",
        _ => voterPartiesOfDelegations(sv4Party) shouldBe Seq(voterB),
      )
    }

    clue("Removing the voter party archives all delegations of the SV") {
      svb(sv4WithVoterB).stop()
      // A second delegation, to the earlier voter party, created outside of the SV app
      sv4Backend.participantClientWithAdminToken.ledger_api_extensions.commands.submitJava(
        actAs = Seq(sv4Party),
        commands = new VoteDelegation(
          dsoParty.toProtoPrimitive,
          sv4Party.toProtoPrimitive,
          voterA.toProtoPrimitive,
        ).create().commands().asScala.toSeq,
        synchronizerId = Some(decentralizedSynchronizerId),
      )
      voterPartiesOfDelegations(sv4Party) should contain theSameElementsAs Seq(voterA, voterB)
      actAndCheck(timeUntilSuccess = 1.minute)(
        "Restart sv4 without a voter party",
        sv4Backend.startSync(),
      )(
        "sv4 archives all its delegations",
        _ => voterPartiesOfDelegations(sv4Party) shouldBe empty,
      )
    }
  }

  // This test case must stay the last one of the suite: it offboards sv4, which any test case after
  // it would need as an SV.
  // The other SVs do not remove sv4's sequencer here, as tests pause the triggers that do by default.
  // Outside of tests, sv4 can only archive the delegation until they have removed it.
  "the SV app archives the delegation of its votes once its SV is offboarded" in { implicit env =>
    val sv4Party = runningSv4().getDsoInfo().svParty
    val sv4WithB = svb(sv4WithVoterB)

    val (voterB, _) = actAndCheck(
      "Voter party B is hosted on bob's validator node, which has vetted splice-dso-governance", {
        bobValidatorBackend.participantClient.upload_dar_unless_exists(dsoGovernanceDarPath)
        allocatePartyOnBob(voterBHint)
      },
    )(
      "sv4's participant sees voter party B hosted",
      voterB =>
        sv4Backend.participantClientWithAdminToken.topology.party_to_participant_mappings
          .list(
            synchronizerId = decentralizedSynchronizerId,
            filterParty = voterB.filterString,
          ) should not be empty,
    )

    loggerFactory.assertLogsSeq(
      SuppressionRule.LoggerNameContains("ReconcileVoteDelegationTrigger") &&
        SuppressionRule.LevelAndAbove(Level.WARN)
    )(
      actAndCheck(timeUntilSuccess = 1.minute)(
        "Restart sv4 with voter party B", {
          runningSv4().stop()
          sv4WithB.startSync()
        },
      )(
        "sv4 delegates its votes to voter party B",
        _ => voterPartiesOfDelegations(sv4Party) shouldBe Seq(voterB),
      ),
      // until sv4 sees bob's participant vet splice-dso-governance, if it has only just vetted it
      entries => forAll(entries)(_.message should include(voterB.toProtoPrimitive)),
    )

    clue("Pause sv4's own automation for its removal from the topology") {
      // A proposal of sv4 sequenced after the other SVs have removed it from the decentralized
      // namespace is reported by Canton as TOPOLOGY_UNAUTHORIZED_TRANSACTION. The other SVs remove
      // sv4 on their own.
      Seq(
        sv4WithB.dsoAutomation.trigger[SvNamespaceMembershipTrigger],
        sv4WithB.dsoAutomation.trigger[SvOffboardingPartyToParticipantProposalTrigger],
      ).foreach(_.pause().futureValue)
    }

    val offboardingDescription = "offboard sv4"
    val (_, voteRequest) = actAndCheck(
      "sv1 requests a vote on offboarding sv4",
      sv1Backend.createVoteRequest(
        sv1Backend.getDsoInfo().svParty.toProtoPrimitive,
        new ARC_DsoRules(
          new SRARC_OffboardSv(new DsoRules_OffboardSv(sv4Party.toProtoPrimitive))
        ),
        "url",
        offboardingDescription,
        sv1Backend.getDsoInfo().dsoRules.payload.config.voteRequestTimeout,
        None,
      ),
    )(
      "the vote request has been created",
      _ =>
        sv1Backend
          .listVoteRequests()
          .filter(_.payload.reason.body == offboardingDescription)
          .loneElement,
    )

    actAndCheck(timeUntilSuccess = 1.minute)(
      // The vote is decided before it expires only once all SVs have voted.
      "sv2, sv3 and sv4 accept the vote",
      Seq(sv2Backend, sv3Backend, sv4WithB).foreach { sv =>
        eventuallySucceeds() {
          sv.castVote(voteRequest.contractId, true, "url", "accept")
        }
      },
    )(
      "sv4 is offboarded, and archives its delegation although its voter party is still configured",
      _ => {
        sv1Backend.getDsoInfo().dsoRules.payload.offboardedSvs.keySet() should contain(
          sv4Party.toProtoPrimitive
        )
        voterPartiesOfDelegations(sv4Party) shouldBe empty
      },
    )

    sv4WithB.stop()

    clue("The other SVs remove sv4 from the decentralized namespace") {
      // So that this is done before the suite ends and its topology is reset, as
      // SvStateManagementIntegrationTest waits for it
      eventually(timeUntilSuccess = 1.minute) {
        sv1Backend.participantClient.topology.decentralized_namespaces
          .list(
            store = TopologyStoreId.Synchronizer(decentralizedSynchronizerId),
            filterNamespace = dsoParty.uid.namespace.toProtoPrimitive,
          )
          .loneElement
          .item
          .owners
          .forgetNE should have size 3
      }
    }
  }

  /** The voter parties of the active delegations of the given SV, as its participant sees them. */
  protected def voterPartiesOfDelegations(svParty: PartyId)(implicit
      env: SpliceTestConsoleEnvironment
  ): Seq[PartyId] =
    sv4Backend.participantClientWithAdminToken.ledger_api_extensions.acs
      .filterJava(VoteDelegation.COMPANION)(svParty, _.data.sv == svParty.toProtoPrimitive)
      .map(delegation => PartyId.tryFromProtoPrimitive(delegation.data.voterParty))

  protected def partyOnBob(config: SpliceConfig, hint: String): PartyId = {
    val bobParticipant =
      ConfigTransforms.getParticipantIds(config.parameters.clock)("bob_validator_user")
    PartyId.tryFromProtoPrimitive(s"$hint::${bobParticipant.split("::").last}")
  }

  protected def allocatePartyOnBob(hint: String)(implicit
      env: SpliceTestConsoleEnvironment
  ): PartyId = {
    val party = partyOnBob(env.environment.config, hint)
    val ledgerApi = bobValidatorBackend.participantClientWithAdminToken.ledger_api
    if (!ledgerApi.parties.list().exists(_.party == party)) {
      ledgerApi.parties.allocate(hint, synchronizerId = Some(decentralizedSynchronizerId))
    }
    party
  }

  private def warnedAbout(voterParty: PartyId, problem: String): Boolean =
    loggerFactory.fetchRecordedLogEntries.exists(entry =>
      entry.message.contains(voterParty.toProtoPrimitive) && entry.message.contains(problem)
    )

  private def unvetDsoGovernanceOnBob()(implicit env: SpliceTestConsoleEnvironment): Unit = {
    val participant = bobValidatorBackend.participantClientWithAdminToken
    val store = TopologyStoreId.Synchronizer(decentralizedSynchronizerId)
    val dsoGovernancePackageIds = DarResources.dsoGovernance.all.map(_.packageId).toSet
    val vetted = participant.topology.vetted_packages
      .list(store = Some(store), filterParticipant = participant.id.filterString)
      .flatMap(_.item.packages.map(_.packageId))
      .filter(dsoGovernancePackageIds.contains)
    if (vetted.nonEmpty) {
      participant.topology.vetted_packages.propose_delta(
        participant.id,
        removes = vetted,
        store = store,
      )
      participant.topology.synchronisation.await_idle()
    }
  }

  /** The one running SV app instance of sv4, with or without a voter party. */
  private def runningSv4()(implicit env: SpliceTestConsoleEnvironment) =
    Seq(sv4Backend, svb(sv4WithVoterA), svb(sv4WithVoterB)).filter(_.is_running).loneElement
}
