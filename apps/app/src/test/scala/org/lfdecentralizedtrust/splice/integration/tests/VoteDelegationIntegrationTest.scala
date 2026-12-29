// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.integration.tests

import com.daml.ledger.api.v2.commands.{Command, DisclosedContract}
import com.daml.ledger.api.v2.interactive.interactive_submission_service.PrepareSubmissionResponse
import com.daml.ledger.javaapi.data.codegen.{ContractId, Exercised, Update}
import com.digitalasset.canton.concurrent.Threading
import com.digitalasset.canton.config.CantonRequireTypes.InstanceName
import com.digitalasset.canton.crypto.{SigningKeyUsage, SigningPrivateKey}
import com.digitalasset.canton.crypto.provider.jce.JcePureCryptoAccess.*
import com.digitalasset.canton.logging.SuppressionRule
import com.digitalasset.canton.topology.PartyId
import com.digitalasset.canton.topology.admin.grpc.TopologyStoreId
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.{
  ActionRequiringConfirmation,
  DsoRules,
  DsoRulesConfig,
  DsoRules_CastVote,
  DsoRules_GrantFeaturedAppRight,
  DsoRules_OffboardSv,
  DsoRules_RequestVote,
  DsoRules_SetConfig,
  Reason,
  Vote,
  VoteRequest,
}
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.actionrequiringconfirmation.ARC_DsoRules
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.dsorules_actionrequiringconfirmation.{
  SRARC_GrantFeaturedAppRight,
  SRARC_OffboardSv,
  SRARC_SetConfig,
}
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.votedelegation.{
  VoteDelegation,
  VoteDelegation_CastVoteResult,
  VoteDelegation_RequestVoteResult,
}
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.voterequestoutcome.{
  VRO_Accepted,
  VRO_Rejected,
}
import org.lfdecentralizedtrust.splice.config.{ConfigTransforms, SpliceConfig}
import org.lfdecentralizedtrust.splice.console.SvAppBackendReference
import org.lfdecentralizedtrust.splice.environment.DarResources
import org.lfdecentralizedtrust.splice.integration.{EnvironmentDefinition, InitialPackageVersions}
import org.lfdecentralizedtrust.splice.integration.tests.SpliceTests.{
  IntegrationTest,
  SpliceTestConsoleEnvironment,
}
import org.lfdecentralizedtrust.splice.store.VoteResultsFilters
import org.lfdecentralizedtrust.splice.sv.automation.singlesv.SvNamespaceMembershipTrigger
import org.lfdecentralizedtrust.splice.sv.automation.singlesv.offboarding.SvOffboardingPartyToParticipantProposalTrigger
import org.lfdecentralizedtrust.splice.util.Contract
import org.slf4j.event.Level

import java.time.temporal.ChronoUnit
import java.time.{Duration, Instant}
import java.util.concurrent.atomic.AtomicReference
import java.util.{Optional, UUID}
import scala.concurrent.duration.DurationInt
import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*
import scala.util.Random

/** The SV app keeps the delegation of its SV's votes as its `voter-party` config says.
  *
  * The config is only read at startup, so the test restarts sv4 under instances that differ from it
  * in their voter party only. The voter parties are hosted on bob's validator node.
  *
  * The voter party requests and casts sv4's votes through the delegation, as a local party and as an
  * externally signed one.
  */
@org.lfdecentralizedtrust.splice.util.scalatesttags.SpliceDsoGovernance_0_1_33
class VoteDelegationIntegrationTest extends IntegrationTest with ExternallySignedPartyTestUtil {

  // The suffix keeps the voter parties fresh on a Canton instance shared with earlier runs.
  private val voterPartySuffix = Random.alphanumeric.take(8).mkString.toLowerCase
  protected val voterAHint = s"vote-delegation-voter-a-$voterPartySuffix"
  protected val voterBHint = s"vote-delegation-voter-b-$voterPartySuffix"

  // sv4 with voter party A or B; sv4 itself has none
  protected val sv4WithVoterA = "sv4VoterALocal"
  protected val sv4WithVoterB = "sv4VoterBLocal"

  // An externally signed voter party, hosted on bob's validator node; the test holds its key.
  private val externalVoter = preGenerateExternalParty(s"vote-delegation-voter-e-$voterPartySuffix")
  private val sv4WithExternalVoter = "sv4VoterExternalLocal"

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
              sv4.copy(voterParty = Some(partyOnBob(config, voterBHint)))) +
            (InstanceName.tryCreate(sv4WithExternalVoter) ->
              sv4.copy(voterParty = Some(externalVoter.partyId)))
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

  // The voter party submits as the SV dApp does: with the DsoRules and vote request contracts it read
  // from Scan disclosed, as its participant does not host the DSO party.
  "a voter party requests and casts its SV's votes through the delegation" in { implicit env =>
    val voterA = partyOnBob(env.environment.config, voterAHint)
    val voterB = partyOnBob(env.environment.config, voterBHint)
    val sv4Party = runningSv4().getDsoInfo().svParty
    val sv4WithB = svb(sv4WithVoterB)

    val (_, delegation) = actAndCheck(timeUntilSuccess = 1.minute)(
      "Restart sv4 with voter party B",
      restartSv4As(sv4WithB),
    )(
      "sv4's participant and the participant of voter party B see sv4's delegation",
      _ => delegationSeenByBoth(sv4Party, voterB),
    )
    val sv4Name = svNameOf(sv4Party)
    val sv2Name = svNameOf(sv2Backend.getDsoInfo().svParty)

    // The DsoRules as voter party B reads them before the vote below replaces them
    val initialDsoRules = currentDsoRules()
    val newThreshold = initialDsoRules.payload.config.numUnclaimedRewardsThreshold.longValue() + 1
    val configReason = s"vote delegation test: new config $voterPartySuffix"
    val (_, configRequest) = actAndCheck(
      "sv1 requests a vote on a new DsoRules configuration",
      sv1Backend.createVoteRequest(
        sv1Backend.getDsoInfo().svParty.toProtoPrimitive,
        setNumUnclaimedRewardsThreshold(initialDsoRules.payload.config, newThreshold),
        "url",
        configReason,
        initialDsoRules.payload.config.voteRequestTimeout,
        None,
      ),
    )(
      "Scan serves the vote request",
      _ => openVoteRequestWithReason(configReason),
    )
    val configVote = trackingCidOf(configRequest)

    val castVoteCommandId = s"vote-delegation-cast-vote-${UUID.randomUUID()}"
    actAndCheck(
      "sv2 accepts, which archives the vote request contract that voter party B has read",
      castVoteAsOperator(sv2Backend, configVote, accept = true),
    )(
      "Scan serves the vote request with sv2's vote",
      _ => voteRequest(configVote).contractId should not be configRequest.contractId,
    )
    clue("Voter party B's vote on the archived contract is rejected when the DSO confirms it") {
      val rejection = rejectionOf(
        submitAsVoter(
          voterB,
          castVoteUpdate(
            delegation,
            initialDsoRules,
            configRequest,
            sv4Party,
            voterB,
            accept = false,
          ),
          Seq(initialDsoRules, configRequest),
          castVoteCommandId,
        )
      )
      rejection should include("LOCAL_VERDICT_INACTIVE_CONTRACTS")
      rejection should include(rejectedContract(configRequest.contractId))
    }
    val (_, voteOfB) = actAndCheck(
      "Voter party B casts sv4's vote again, on the current contract and under the same command id", {
        val dsoRules = currentDsoRules()
        val request = voteRequest(configVote)
        submitAsVoter(
          voterB,
          castVoteUpdate(delegation, dsoRules, request, sv4Party, voterB, accept = false),
          Seq(dsoRules, request),
          castVoteCommandId,
        ).voteRequest
      },
    )(
      "Scan serves sv4's vote as cast by voter party B",
      (cid: VoteRequest.ContractId) => {
        val request = voteRequest(configVote)
        request.contractId shouldBe cid
        val vote = request.payload.votes.asScala.get(sv4Name).value
        vote.accept shouldBe false
        vote.optVoterParty.toScala shouldBe Some(voterB.toProtoPrimitive)
        request
      },
    )
    clue("Voter party B cannot change sv4's vote before the vote cooldown has passed") {
      val dsoRules = currentDsoRules()
      val rejection = rejectionOf(
        submitAsVoter(
          voterB,
          castVoteUpdate(delegation, dsoRules, voteOfB, sv4Party, voterB, accept = true),
          Seq(dsoRules, voteOfB),
        )
      )
      // fails when the voter party's participant interprets the command
      rejection should include("DAML_FAILURE")
      rejection should include("stdlib.daml.com/deadline-not-exceeded")
    }

    val requestReason = s"vote delegation test: request of voter party B $voterPartySuffix"
    val (requestOfB, _) = actAndCheck(
      "Voter party B requests a vote on behalf of sv4", {
        val dsoRules = currentDsoRules()
        submitAsVoter(
          voterB,
          requestVoteUpdate(
            delegation,
            dsoRules,
            sv4Party,
            voterB,
            grantFeaturedAppRight(voterB),
            requestReason,
          ),
          Seq(dsoRules),
        ).voteRequest
      },
    )(
      "Scan serves the vote request as requested by voter party B, with sv4's vote cast by B",
      (cid: VoteRequest.ContractId) => {
        val request = voteRequest(cid).payload
        request.requester shouldBe sv4Name
        request.optRequesterVoterParty.toScala shouldBe Some(voterB.toProtoPrimitive)
        val vote = request.votes.asScala.get(sv4Name).value
        vote.accept shouldBe true
        vote.optVoterParty.toScala shouldBe Some(voterB.toProtoPrimitive)
      },
    )

    clue("Scan and the SV app show the voter party on both vote requests") {
      eventually() {
        val requests = sv1ScanBackend.listVoteRequestsV1()
        trackingCidsOf(
          requests.filter(request => involves(request.payload, voterB))
        ) should contain theSameElementsAs Seq(configVote, requestOfB)
        trackingCidsOf(
          requests.filter(request => involves(request.payload, voterA))
        ) should contain noneOf (configVote, requestOfB)
        val inSvApp =
          sv1Backend
            .listVoteRequests()
            .map(request => trackingCidOf(request) -> request.payload)
            .toMap
        inSvApp
          .get(configVote)
          .value
          .votes
          .asScala
          .get(sv4Name)
          .value
          .optVoterParty
          .toScala shouldBe Some(voterB.toProtoPrimitive)
        inSvApp.get(requestOfB).value.optRequesterVoterParty.toScala shouldBe Some(
          voterB.toProtoPrimitive
        )
      }
    }

    actAndCheck(timeUntilSuccess = 1.minute)(
      "Once the vote cooldown has passed, voter party B changes sv4's vote to accept, the third acceptance", {
        waitForVoteCooldown(voteOfB, sv4Name)
        val dsoRules = currentDsoRules()
        val request = voteRequest(configVote)
        submitAsVoter(
          voterB,
          castVoteUpdate(delegation, dsoRules, request, sv4Party, voterB, accept = true),
          Seq(dsoRules, request),
        )
      },
    )(
      "The vote request is accepted and the new configuration takes effect",
      _ => {
        sv1ScanBackend.lookupVoteRequestV1(configVote) shouldBe None
        currentDsoRules().payload.config.numUnclaimedRewardsThreshold
          .longValue() shouldBe newThreshold
      },
    )
    clue(
      "Voter party B's request with the replaced DsoRules is rejected when the DSO confirms it"
    ) {
      val rejection = rejectionOf(
        submitAsVoter(
          voterB,
          requestVoteUpdate(
            delegation,
            initialDsoRules,
            sv4Party,
            voterB,
            grantFeaturedAppRight(voterB),
            s"$requestReason (replaced DsoRules)",
          ),
          Seq(initialDsoRules),
        )
      )
      rejection should include("LOCAL_VERDICT_INACTIVE_CONTRACTS")
      rejection should include(rejectedContract(initialDsoRules.contractId))
    }

    actAndCheck(
      "Once the vote cooldown has passed, sv4's operator rejects the request of voter party B, which replaces B's vote", {
        waitForVoteCooldown(voteRequest(requestOfB), sv4Name)
        castVoteAsOperator(sv4WithB, requestOfB, accept = false)
      },
    )(
      "Scan serves sv4's vote as cast by its operator, and the request as requested by voter party B",
      _ => {
        val request = voteRequest(requestOfB).payload
        val vote = request.votes.asScala.get(sv4Name).value
        vote.accept shouldBe false
        vote.optVoterParty.toScala shouldBe None
        request.optRequesterVoterParty.toScala shouldBe Some(voterB.toProtoPrimitive)
        trackingCidsOf(
          sv1ScanBackend.listVoteRequestsV1().filter(r => involves(r.payload, voterB))
        ) shouldBe Seq(requestOfB)
      },
    )

    actAndCheck(timeUntilSuccess = 1.minute)(
      "sv4's operator removes the voter party: restart sv4 without one",
      restartSv4As(sv4Backend),
    )(
      "sv4's delegation to voter party B is archived",
      _ => {
        voterPartiesOfDelegations(sv4Party) shouldBe empty
        delegationsVisibleTo(voterB) shouldBe empty
      },
    )
    clue("Voter party B can no longer vote or request votes") {
      val dsoRules = currentDsoRules()
      val request = voteRequest(requestOfB)
      val voteRejection = rejectionOf(
        submitAsVoter(
          voterB,
          castVoteUpdate(delegation, dsoRules, request, sv4Party, voterB, accept = true),
          Seq(dsoRules, request),
        )
      )
      val requestRejection = rejectionOf(
        submitAsVoter(
          voterB,
          requestVoteUpdate(
            delegation,
            dsoRules,
            sv4Party,
            voterB,
            grantFeaturedAppRight(voterB),
            s"$requestReason (no delegation)",
          ),
          Seq(dsoRules),
        )
      )
      // fails when the voter party's participant interprets the command, as it saw the archive
      forAll(Seq(voteRejection, requestRejection)) { rejection =>
        rejection should include("CONTRACT_NOT_FOUND")
        rejection should include(rejectedContract(delegation))
      }
    }

    actAndCheck(
      "sv2 rejects the request of voter party B",
      castVoteAsOperator(sv2Backend, requestOfB, accept = false),
    )(
      "Scan serves sv2's vote",
      _ => voteRequest(requestOfB).payload.votes.asScala.get(sv2Name).value.accept shouldBe false,
    )
    actAndCheck(timeUntilSuccess = 1.minute)(
      "sv3 rejects the request of voter party B, the third rejection",
      castVoteAsOperator(sv3Backend, requestOfB, accept = false),
    )(
      "The vote request is rejected",
      _ => sv1ScanBackend.lookupVoteRequestV1(requestOfB) shouldBe None,
    )

    clue(
      "Scan and the SV app show the voter party in the vote results"
    ) {
      waitForVotesStore()
      eventually() {
        val (allResults, _) = sv1ScanBackend.listVoteResultsV1(VoteResultsFilters(), 50)
        val results = allResults.filter(result => involves(result.voteResult.request, voterB))
        val resultByTrackingCid =
          results
            .map(result => result.voteResult.request.trackingCid.toScala -> result.voteResult)
            .toMap
        resultByTrackingCid.keySet shouldBe Set(Some(configVote), Some(requestOfB))
        val configResult = resultByTrackingCid.get(Some(configVote)).value
        configResult.outcome shouldBe a[VRO_Accepted]
        configResult.request.votes.asScala
          .get(sv4Name)
          .value
          .optVoterParty
          .toScala shouldBe Some(voterB.toProtoPrimitive)
        val requestResult = resultByTrackingCid.get(Some(requestOfB)).value
        requestResult.outcome shouldBe a[VRO_Rejected]
        requestResult.request.optRequesterVoterParty.toScala shouldBe Some(voterB.toProtoPrimitive)
        requestResult.request.votes.asScala.get(sv4Name).value.optVoterParty.toScala shouldBe None
        allResults.filter(result => involves(result.voteResult.request, voterA)) shouldBe empty
        val (svAppResults, _) = sv1Backend.listVoteRequestResults(VoteResultsFilters(), 50)
        val svAppResultByTrackingCid =
          svAppResults.map(result => result.request.trackingCid.toScala -> result.request).toMap
        svAppResultByTrackingCid
          .get(Some(configVote))
          .value
          .votes
          .asScala
          .get(sv4Name)
          .value
          .optVoterParty
          .toScala shouldBe Some(voterB.toProtoPrimitive)
        svAppResultByTrackingCid
          .get(Some(requestOfB))
          .value
          .optRequesterVoterParty
          .toScala shouldBe Some(voterB.toProtoPrimitive)
      }
    }
  }

  "an externally signed voter party votes through the delegation" in { implicit env =>
    val voter = clue("Onboard an externally signed voter party on bob's validator node") {
      val onboarding = onboardExternalParty(bobValidatorBackend, externalVoter)
      eventually() {
        // so that sv4 does not warn that the voter party is not hosted
        sv4Backend.participantClientWithAdminToken.topology.party_to_participant_mappings
          .list(
            synchronizerId = decentralizedSynchronizerId,
            filterParty = onboarding.party.filterString,
          ) should not be empty
      }
      onboarding
    }
    val sv4Party = runningSv4().getDsoInfo().svParty
    val (_, delegation) = actAndCheck(timeUntilSuccess = 1.minute)(
      "Restart sv4 with the external voter party",
      restartSv4As(svb(sv4WithExternalVoter)),
    )(
      "sv4's participant and the participant hosting the external voter party see sv4's delegation",
      _ => delegationSeenByBoth(sv4Party, voter.party),
    )
    val sv4Name = svNameOf(sv4Party)

    val reason = s"vote delegation test: external voter party $voterPartySuffix"
    val (_, initialRequest) = actAndCheck(
      "sv1 requests a vote",
      sv1Backend.createVoteRequest(
        sv1Backend.getDsoInfo().svParty.toProtoPrimitive,
        grantFeaturedAppRight(voter.party),
        "url",
        reason,
        currentDsoRules().payload.config.voteRequestTimeout,
        None,
      ),
    )(
      "Scan serves the vote request",
      _ => openVoteRequestWithReason(reason),
    )
    val sv1Request = trackingCidOf(initialRequest)
    val dsoRules = currentDsoRules()
    val commandId = s"vote-delegation-external-vote-${UUID.randomUUID()}"
    awaitSvReadyToVote(sv2Backend, sv1Request)
    val overtakenVote = clue("The external voter party prepares sv4's vote") {
      val prepared = prepareAsExternalVoter(
        voter,
        castVoteUpdate(delegation, dsoRules, initialRequest, sv4Party, voter.party, accept = false),
        Seq(dsoRules, initialRequest),
        commandId,
      )
      // The vote reads the ledger time, so preparing it fixes the ledger time: the voter party must
      // sign and execute it within the synchronizer's ledger time record time tolerance.
      val metadata = prepared.getPreparedTransaction.getMetadata
      metadata.minLedgerEffectiveTime shouldBe Some(metadata.preparationTime)
      metadata.maxLedgerEffectiveTime shouldBe Some(metadata.preparationTime)
      prepared
    }
    actAndCheck(
      "Before the external voter party signs, sv2 rejects, which archives the vote request contract",
      castVoteAsOperator(sv2Backend, sv1Request, accept = false),
    )(
      "Scan serves the vote request with sv2's vote",
      _ => voteRequest(sv1Request).contractId should not be initialRequest.contractId,
    )
    clue("The signed vote on the archived contract is rejected when the DSO confirms it") {
      val rejection = rejectionOf(executeAsExternalVoter(voter, overtakenVote))
      rejection should include("LOCAL_VERDICT_INACTIVE_CONTRACTS")
      rejection should include(rejectedContract(initialRequest.contractId))
    }
    actAndCheck(
      "The external voter party prepares and signs sv4's vote again, on the current contract and under the same command id", {
        val request = voteRequest(sv1Request)
        executeAsExternalVoter(
          voter,
          prepareAsExternalVoter(
            voter,
            castVoteUpdate(delegation, dsoRules, request, sv4Party, voter.party, accept = false),
            Seq(dsoRules, request),
            commandId,
          ),
        )
      },
    )(
      "Scan serves sv4's vote as cast by the external voter party",
      _ => {
        val vote = voteRequest(sv1Request).payload.votes.asScala.get(sv4Name).value
        vote.accept shouldBe false
        vote.optVoterParty.toScala shouldBe Some(voter.party.toProtoPrimitive)
      },
    )
    actAndCheck(timeUntilSuccess = 1.minute)(
      "sv3 rejects, the third rejection",
      castVoteAsOperator(sv3Backend, sv1Request, accept = false),
    )(
      "The vote request is rejected",
      _ => sv1ScanBackend.lookupVoteRequestV1(sv1Request) shouldBe None,
    )
    clue(
      "Scan's vote results show the external voter party"
    ) {
      waitForVotesStore()
      eventually() {
        val (allResults, _) = sv1ScanBackend.listVoteResultsV1(VoteResultsFilters(), 50)
        val results = allResults.filter(result => involves(result.voteResult.request, voter.party))
        inside(results) { case Seq(result) =>
          result.voteResult.request.trackingCid.toScala shouldBe Some(sv1Request)
          result.voteResult.outcome shouldBe a[VRO_Rejected]
          result.voteResult.request.votes.asScala
            .get(sv4Name)
            .value
            .optVoterParty
            .toScala shouldBe Some(voter.party.toProtoPrimitive)
        }
      }
    }

    clue("A vote request prepared before the delegation is archived is rejected when executed") {
      val dsoRules = currentDsoRules()
      val prepared = prepareAsExternalVoter(
        voter,
        requestVoteUpdate(
          delegation,
          dsoRules,
          sv4Party,
          voter.party,
          grantFeaturedAppRight(voter.party),
          s"$reason (delegation archived)",
        ),
        Seq(dsoRules),
      )
      // as when sv4's operator changes the voter party while the voter party signs
      archiveDelegation(sv4Party, delegation)
      // Executing does not interpret the transaction again, so the archive only shows when the
      // participants confirm it.
      val rejection = rejectionOf(executeAsExternalVoter(voter, prepared))
      rejection should include("LOCAL_VERDICT_INACTIVE_CONTRACTS")
      rejection should include(rejectedContract(delegation))
    }
    val recreatedDelegation = clue("sv4 delegates its votes again, as its config says") {
      eventually(timeUntilSuccess = 1.minute) {
        val delegations = delegationsVisibleTo(voter.party)
        delegations should have size 1
        delegations should not contain delegation
        delegations.headOption.value
      }
    }
    actAndCheck(timeUntilSuccess = 1.minute)(
      "sv4's operator removes the voter party: restart sv4 without one",
      restartSv4As(sv4Backend),
    )(
      "sv4's delegation to the external voter party is archived",
      _ => {
        voterPartiesOfDelegations(sv4Party) shouldBe empty
        delegationsVisibleTo(voter.party) shouldBe empty
      },
    )
    clue("The external voter party can no longer prepare a vote request") {
      val dsoRules = currentDsoRules()
      val rejection = rejectionOf(
        prepareAsExternalVoter(
          voter,
          requestVoteUpdate(
            recreatedDelegation,
            dsoRules,
            sv4Party,
            voter.party,
            grantFeaturedAppRight(voter.party),
            s"$reason (no delegation)",
          ),
          Seq(dsoRules),
        )
      )
      rejection should include("CONTRACT_NOT_FOUND")
      rejection should include(rejectedContract(recreatedDelegation))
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
      // With the vote of sv1, which requested it, these two decide the vote. The SVs close the request
      // as soon as it is decided, so a vote of sv4 after them could come too late.
      "sv2 and sv3 accept the vote",
      Seq(sv2Backend, sv3Backend).foreach { sv =>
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
    delegationsOf(svParty)
      .map(delegation => PartyId.tryFromProtoPrimitive(delegation.data.voterParty))

  private def delegationsOf(svParty: PartyId)(implicit
      env: SpliceTestConsoleEnvironment
  ): Seq[VoteDelegation.Contract] =
    sv4Backend.participantClientWithAdminToken.ledger_api_extensions.acs
      .filterJava(VoteDelegation.COMPANION)(svParty, _.data.sv == svParty.toProtoPrimitive)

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

  /** The SV app instances of sv4, with and without a voter party. At most one of them runs. */
  private def sv4Instances(implicit env: SpliceTestConsoleEnvironment): Seq[SvAppBackendReference] =
    Seq(sv4Backend, svb(sv4WithVoterA), svb(sv4WithVoterB), svb(sv4WithExternalVoter))

  /** Stops whichever instance of sv4 runs, and starts the given one. */
  private def restartSv4As(instance: SvAppBackendReference)(implicit
      env: SpliceTestConsoleEnvironment
  ): Unit = {
    sv4Instances.filter(_.is_running).foreach(_.stop())
    instance.startSync()
  }

  /** The active delegations to the given voter party, as the participant hosting it sees them. */
  private def delegationsVisibleTo(voterParty: PartyId)(implicit
      env: SpliceTestConsoleEnvironment
  ): Seq[VoteDelegation.ContractId] =
    bobValidatorBackend.participantClientWithAdminToken.ledger_api_extensions.acs
      .filterJava(VoteDelegation.COMPANION)(
        voterParty,
        _.data.voterParty == voterParty.toProtoPrimitive,
      )
      .map(_.id)

  /** The delegation of the given SV to the given voter party, once both the SV's participant and the
    * one hosting the voter party see it. They do not see it at the same time, and until then the
    * latter may still show an earlier delegation.
    */
  private def delegationSeenByBoth(svParty: PartyId, voterParty: PartyId)(implicit
      env: SpliceTestConsoleEnvironment
  ): VoteDelegation.ContractId = {
    val delegation = delegationsOf(svParty).loneElement
    delegation.data.voterParty shouldBe voterParty.toProtoPrimitive
    delegationsVisibleTo(voterParty) shouldBe Seq(delegation.id)
    delegation.id
  }

  private def archiveDelegation(svParty: PartyId, delegation: VoteDelegation.ContractId)(implicit
      env: SpliceTestConsoleEnvironment
  ): Unit =
    sv4Backend.participantClientWithAdminToken.ledger_api_extensions.commands.submitJava(
      actAs = Seq(svParty),
      commands = delegation.exerciseArchive().commands().asScala.toSeq,
      synchronizerId = Some(decentralizedSynchronizerId),
    )

  private def currentDsoRules()(implicit
      env: SpliceTestConsoleEnvironment
  ): Contract[DsoRules.ContractId, DsoRules] =
    sv1ScanBackend.getDsoInfoV1().dsoRules.contract

  private def svNameOf(svParty: PartyId)(implicit env: SpliceTestConsoleEnvironment): String =
    currentDsoRules().payload.svs.asScala.get(svParty.toProtoPrimitive).value.name

  /** The current contract of the vote request with the given tracking id, as Scan serves it. */
  private def voteRequest(trackingCid: VoteRequest.ContractId)(implicit
      env: SpliceTestConsoleEnvironment
  ): Contract[VoteRequest.ContractId, VoteRequest] =
    sv1ScanBackend.lookupVoteRequestV1(trackingCid).value

  private def openVoteRequestWithReason(reasonBody: String)(implicit
      env: SpliceTestConsoleEnvironment
  ): Contract[VoteRequest.ContractId, VoteRequest] =
    sv1ScanBackend.listVoteRequestsV1().find(_.payload.reason.body == reasonBody).value

  /** Whether the voter party requested the vote or cast one of its votes. */
  private def involves(request: VoteRequest, voterParty: PartyId): Boolean = {
    val party = voterParty.toProtoPrimitive
    request.optRequesterVoterParty.toScala.contains(party) ||
    request.votes.asScala.values.exists(_.optVoterParty.toScala.contains(party))
  }

  private def trackingCidOf(
      request: Contract[VoteRequest.ContractId, VoteRequest]
  ): VoteRequest.ContractId =
    request.payload.trackingCid.toScala.getOrElse(request.contractId)

  private def trackingCidsOf(
      requests: Seq[Contract[VoteRequest.ContractId, VoteRequest]]
  ): Seq[VoteRequest.ContractId] =
    requests.map(trackingCidOf)

  /** Casts the vote of the SV's operator through its SV app, on the contract that Scan serves. */
  private def castVoteAsOperator(
      sv: SvAppBackendReference,
      trackingCid: VoteRequest.ContractId,
      accept: Boolean,
  )(implicit env: SpliceTestConsoleEnvironment): Unit = {
    awaitSvReadyToVote(sv, trackingCid)
    sv.castVote(trackingCid, accept, "url", s"${sv.name} ${if (accept) "accepts" else "rejects"}")
  }

  /** Waits until the SV app sees the DsoRules and the vote request that Scan serves. Its vote uses
    * both, and when it retries, it does not read the DsoRules again.
    */
  private def awaitSvReadyToVote(
      sv: SvAppBackendReference,
      trackingCid: VoteRequest.ContractId,
  )(implicit env: SpliceTestConsoleEnvironment): Unit =
    eventually() {
      sv.getDsoInfo().dsoRules.contractId shouldBe currentDsoRules().contractId
      sv.listVoteRequests()
        .find(trackingCidOf(_) == trackingCid)
        .map(_.contractId) shouldBe Some(voteRequest(trackingCid).contractId)
    }

  /** Waits until the vote cooldown since the SV's vote on the given vote request contract has passed. */
  private def waitForVoteCooldown(
      request: Contract[VoteRequest.ContractId, VoteRequest],
      svName: String,
  )(implicit env: SpliceTestConsoleEnvironment): Unit = {
    val cooldown = currentDsoRules().payload.config.voteCooldownTime.toScala
      .fold(Duration.ofMinutes(1))(relTime => Duration.of(relTime.microseconds, ChronoUnit.MICROS))
    val castAt = request.payload.votes.asScala.get(svName).value.optCastAt.toScala.value
    // with some slack, as the ledger time of the next vote must be past the cooldown
    val millisToWait =
      Duration.between(Instant.now(), castAt.plus(cooldown).plusSeconds(3)).toMillis
    if (millisToWait > 0) Threading.sleep(millisToWait)
  }

  /** Waits until Scan serves vote results from its votes store. */
  private def waitForVotesStore()(implicit env: SpliceTestConsoleEnvironment): Unit =
    eventually(timeUntilSuccess = 1.minute) {
      sv1ScanBackend.appState.votesStore.isBackfillingComplete().futureValue shouldBe true
      sv1ScanBackend.appState.votesStore.isTranscodingComplete().futureValue shouldBe true
    }

  private def castVoteUpdate(
      delegation: VoteDelegation.ContractId,
      dsoRules: Contract[DsoRules.ContractId, DsoRules],
      request: Contract[VoteRequest.ContractId, VoteRequest],
      sv: PartyId,
      voterParty: PartyId,
      accept: Boolean,
  ): Update[Exercised[VoteDelegation_CastVoteResult]] =
    delegation.exerciseVoteDelegation_CastVote(
      dsoRules.contractId,
      new DsoRules_CastVote(
        request.contractId,
        new Vote(
          sv.toProtoPrimitive,
          accept,
          new Reason("url", s"cast by voter party ${voterParty.toProtoPrimitive}"),
          Optional.empty(),
          Optional.empty(),
        ),
        Optional.of(voterParty.toProtoPrimitive),
      ),
    )

  private def requestVoteUpdate(
      delegation: VoteDelegation.ContractId,
      dsoRules: Contract[DsoRules.ContractId, DsoRules],
      sv: PartyId,
      voterParty: PartyId,
      action: ActionRequiringConfirmation,
      reasonBody: String,
  ): Update[Exercised[VoteDelegation_RequestVoteResult]] =
    delegation.exerciseVoteDelegation_RequestVote(
      dsoRules.contractId,
      new DsoRules_RequestVote(
        sv.toProtoPrimitive,
        action,
        new Reason("url", reasonBody),
        Optional.empty(),
        Optional.empty(),
        Optional.of(voterParty.toProtoPrimitive),
      ),
    )

  /** Submits as the given voter party, which is hosted on bob's participant. */
  private def submitAsVoter[R](
      voterParty: PartyId,
      update: Update[Exercised[R]],
      disclosed: Seq[Contract[?, ?]],
      commandId: String = UUID.randomUUID().toString,
  )(implicit env: SpliceTestConsoleEnvironment): R =
    bobValidatorBackend.participantClientWithAdminToken.ledger_api_extensions.commands
      .submitWithResult(
        userId = bobValidatorBackend.config.ledgerApiUser,
        actAs = Seq(voterParty),
        readAs = Seq.empty,
        update = update,
        commandId = Some(commandId),
        synchronizerId = Some(decentralizedSynchronizerId),
        disclosedContracts = disclosed.map(_.toDisclosedContract),
      )
      .exerciseResult

  /** Prepares a transaction of the external voter party, for it to sign, as a wallet does. */
  private def prepareAsExternalVoter(
      voter: OnboardingResult,
      update: Update[?],
      disclosed: Seq[Contract[?, ?]],
      commandId: String = UUID.randomUUID().toString,
  )(implicit env: SpliceTestConsoleEnvironment): PrepareSubmissionResponse =
    bobValidatorBackend.participantClientWithAdminToken.ledger_api.interactive_submission.prepare(
      actAs = Seq(voter.party),
      commands =
        update.commands.asScala.toSeq.map(command => Command.fromJavaProto(command.toProtoCommand)),
      synchronizerId = Some(decentralizedSynchronizerId),
      commandId = commandId,
      readAs = Seq(voter.party),
      disclosedContracts =
        disclosed.map(contract => DisclosedContract.fromJavaProto(contract.toDisclosedContract)),
      userId = bobValidatorBackend.config.ledgerApiUser,
    )

  /** Signs the prepared transaction with the external voter party's key and executes it. */
  private def executeAsExternalVoter(voter: OnboardingResult, prepared: PrepareSubmissionResponse)(
      implicit env: SpliceTestConsoleEnvironment
  ): Unit = {
    val signature = crypto(env.executionContext)
      .signBytes(
        prepared.preparedTransactionHash,
        voter.privateKey.asInstanceOf[SigningPrivateKey],
        usage = SigningKeyUsage.ProtocolOnly,
      )
      .value
    bobValidatorBackend.participantClientWithAdminToken.ledger_api.interactive_submission
      .execute_and_wait_for_transaction(
        preparedTransaction = prepared.getPreparedTransaction,
        transactionSignatures = Map(voter.party -> Seq(signature)),
        submissionId = UUID.randomUUID().toString,
        hashingSchemeVersion = prepared.hashingSchemeVersion,
        userId = bobValidatorBackend.config.ledgerApiUser,
      )
  }

  /** Runs a submission that fails, and returns the error that the console logs about it. */
  private def rejectionOf(submission: => Any): String = {
    val error = new AtomicReference("")
    assertThrowsAndLogsCommandFailures(
      submission,
      entry => {
        error.set(entry.message)
        succeed
      },
    )
    error.get()
  }

  /** How the error of a rejected submission names the contract that it was rejected for. The contract
    * id alone would not do, as the console also logs the submission itself, which has the ids of the
    * contracts it uses.
    */
  private def rejectedContract(contractId: ContractId[?]): String =
    s"CONTRACT_ID=>${contractId.contractId}"

  private def grantFeaturedAppRight(provider: PartyId): ActionRequiringConfirmation =
    new ARC_DsoRules(
      new SRARC_GrantFeaturedAppRight(
        new DsoRules_GrantFeaturedAppRight(
          provider.toProtoPrimitive,
          Optional.empty(),
          Optional.empty(),
          Optional.empty(),
        )
      )
    )

  private def setNumUnclaimedRewardsThreshold(
      config: DsoRulesConfig,
      threshold: Long,
  ): ActionRequiringConfirmation =
    new ARC_DsoRules(
      new SRARC_SetConfig(
        new DsoRules_SetConfig(
          new DsoRulesConfig(
            threshold,
            config.numMemberTrafficContractsThreshold,
            config.actionConfirmationTimeout,
            config.svOnboardingRequestTimeout,
            config.svOnboardingConfirmedTimeout,
            config.voteRequestTimeout,
            config.dsoDelegateInactiveTimeout,
            config.synchronizerNodeConfigLimits,
            config.maxTextLength,
            config.decentralizedSynchronizer,
            config.nextScheduledSynchronizerUpgrade,
            config.voteCooldownTime,
            config.nextScheduledLogicalSynchronizerUpgrade,
            config.svOperationsSwitchOverTimes,
          ),
          Optional.empty(),
        )
      )
    )

  /** The one running SV app instance of sv4, with or without a voter party. */
  private def runningSv4()(implicit env: SpliceTestConsoleEnvironment) =
    sv4Instances.filter(_.is_running).loneElement
}
