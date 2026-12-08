// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.integration.tests

import cats.data.NonEmptyList
import com.digitalasset.canton.SynchronizerAlias
import com.digitalasset.canton.admin.api.client.data.GrpcSequencerConnection
import com.digitalasset.canton.admin.api.client.data.SubmissionRequestAmplificationAccess.*
import com.digitalasset.canton.config.CantonRequireTypes.InstanceName
import com.digitalasset.canton.config.{
  FullClientConfig,
  NonNegativeDuration,
  SequencerApiClientConfig,
}
import com.digitalasset.canton.config.RequireTypes.{
  NonNegativeInt,
  NonNegativeLong,
  Port,
  PositiveInt,
}
import com.digitalasset.canton.sequencing.SubmissionRequestAmplification
import com.digitalasset.canton.synchronizer.mediator.RemoteMediatorConfig
import com.digitalasset.canton.synchronizer.sequencer.config.RemoteSequencerConfig
import com.digitalasset.canton.topology.Member
import com.digitalasset.canton.topology.admin.grpc.TopologyStoreId
import com.digitalasset.canton.topology.transaction.ParticipantPermission
import org.lfdecentralizedtrust.splice.config.Thresholds
import org.lfdecentralizedtrust.splice.console.{MediatorClientReference, SequencerClientReference}
import org.lfdecentralizedtrust.splice.integration.EnvironmentDefinition
import org.lfdecentralizedtrust.splice.integration.tests.SpliceTests.{
  IntegrationTest,
  SpliceTestConsoleEnvironment,
}
import org.lfdecentralizedtrust.splice.util.StandaloneCanton
import org.lfdecentralizedtrust.splice.validator.config.{
  ValidatorAppBackendConfig,
  ValidatorExtraSynchronizerConfig,
  ValidatorExtraSynchronizerSequencersConfig,
}

import scala.concurrent.duration.*

/** Runs a dedicated synchronizer on four BFT nodes with one sync operator per node. A validator
  * connects its participant to all four sequencers, and the test checks that every node grants it
  * unlimited traffic and that the nodes agree on what it consumes.
  */
class SyncOperatorBftIntegrationTest extends IntegrationTest with StandaloneCanton {

  override def dbsSuffix = "sync_operator_bft"

  // The nodes' databases, see standalone-sync-operator-bft.conf, and the databases of operators 2
  // to 4, see sync-operator-bft-topology.conf.
  override def usesDbs: Seq[String] =
    (1 to 4).flatMap(n =>
      Seq(
        s"sequencer_${dbsSuffix}_$n",
        s"sequencer_driver_${dbsSuffix}_$n",
        s"mediator_${dbsSuffix}_$n",
      )
    ) ++ (2 to 4).map(n => s"splice_apps_${dbsSuffix}_$n") ++ super.usesDbs

  private val synchronizerAlias = SynchronizerAlias.tryCreate("syncOperatorBft")

  override def environmentDefinition: SpliceEnvironmentDefinition =
    EnvironmentDefinition
      .fromResources(
        Seq(
          "simple-topology-1sv.conf",
          "sync-operator-topology.conf",
          "sync-operator-bft-topology.conf",
        ),
        this.getClass.getSimpleName,
      )
      // The test runs on its own synchronizer. Splitwell has a zero base traffic rate under
      // start-canton.sh -t, so a participant connected to it cannot vet the admin workflow
      // packages there, and the participant's later synchronizer connections wait on that.
      .withValidatorsDisconnectedFromSplitwell(
        "aliceValidator",
        "bobValidator",
        "splitwellValidator",
      )
      .withStandardSetup
      .addConfigTransform((_, config) => {
        val aliceValidator = config.validatorApps(InstanceName.tryCreate("aliceValidator"))
        config.copy(validatorApps =
          config.validatorApps +
            // The instance that connects alice's participant to all four sequencers, started once
            // the participant is admitted.
            (InstanceName.tryCreate("aliceValidatorLocal") -> aliceValidator.copy(domains =
              aliceValidator.domains.copy(extra =
                Seq(
                  ValidatorExtraSynchronizerConfig(
                    synchronizerAlias,
                    sequencers = Some(
                      ValidatorExtraSynchronizerSequencersConfig(
                        NonEmptyList
                          .of(1, 2, 3, 4)
                          .map(n => s"http://localhost:${sequencerPublicPort(n)}")
                      )
                    ),
                  )
                )
              )
            ))
        )
      })
      // The operators can only start once their synchronizer is bootstrapped.
      .withManualStart

  "sync operators" should {

    "run a dedicated synchronizer on four BFT nodes" in { implicit env =>
      initDsoWithSv1Only()
      startAllSync(aliceValidatorBackend, splitwellValidatorBackend)
      withBootstrappedCanton(
        Seq(testResourcesPath / "standalone-sync-operator-bft.conf"),
        testResourcesPath / "standalone-sync-operator-bft-bootstrap.sc",
        "sync-operator-bft",
      ) {
        val nodes = (1 to 4).map(node)

        val synchronizerId = clue("the four nodes bootstrap the synchronizer") {
          // Each node reports the synchronizer it serves once the bootstrap script has run.
          eventually(3.minutes) {
            forAll(nodes)(_.mediator.health.status.successOption should not be empty)
            nodes
              .map(_.sequencer.health.status.successOption.map(_.synchronizerId))
              .distinct
              .loneElement
              .value
              .logical
          }
        }

        clue("the synchronizer runs on all four sequencers and mediators") {
          eventually(1.minute) {
            val sequencerState = nodes.head.sequencer.topology.sequencers
              .list(store = Some(TopologyStoreId.Synchronizer(synchronizerId)))
              .loneElement
              .item
            sequencerState.active.forgetNE should contain theSameElementsAs nodes.map(
              _.sequencer.id
            )
            // The bootstrap script raises it from the one that genesis sets.
            sequencerState.threshold shouldBe Thresholds.sequencerConnectionsSizeThreshold(
              nodes.size
            )
          }
          val mediatorState = nodes.head.sequencer.topology.mediators
            .list(Some(synchronizerId), group = Some(NonNegativeInt.zero))
            .loneElement
            .item
          mediatorState.active.forgetNE should contain theSameElementsAs nodes.map(_.mediator.id)
          mediatorState.threshold shouldBe Thresholds.mediatorDomainStateThreshold(nodes.size)
        }

        clue("the four sequencers order together") {
          eventually() {
            forAll(nodes)(
              _.sequencer.bft
                .get_ordering_topology()
                .sequencerIds should contain theSameElementsAs nodes.map(_.sequencer.id)
            )
          }
        }

        clue("every node runs traffic control with a zero base rate and restricted onboarding") {
          // Each operator checks this on its own node when it starts.
          eventually(1.minute) {
            forAll(nodes) { n =>
              val parameters = n.sequencer.topology.synchronizer_parameters
                .get_dynamic_synchronizer_parameters(synchronizerId)
              parameters.trafficControl.map(_.maxBaseTrafficAmount) shouldBe
                Some(NonNegativeLong.zero)
              parameters.onboardingRestriction.isRestricted shouldBe true
            }
          }
        }

        val operators = syncOperatorBackend +: (2 to 4).map(n => syncop(s"syncOperator$n"))
        operators.foreach(_.start())
        operators.foreach(_.waitForInitialization())

        // A member's traffic limit and consumed traffic as each node reports it.
        def trafficOnEachNode(member: Member) =
          nodes.map(
            _.sequencer.traffic_control
              .traffic_state_of_members(Seq(member))
              .trafficStates
              .get(member)
              .map(state => (state.extraTrafficPurchased.value, state.extraTrafficConsumed.value))
          )

        clue("the operators grant the mediators unlimited traffic") {
          eventually(1.minute) {
            forAll(nodes)(n =>
              trafficOnEachNode(n.mediator.id).map(_.map(_._1)) shouldBe Seq.fill(nodes.size)(
                Some(NonNegativeLong.maxValue.value)
              )
            )
          }
        }

        val participant = aliceValidatorBackend.participantClientWithAdminToken
        val member = participant.id

        // Changes to the synchronizer's topology take three of the four owners, see
        // standalone-sync-operator-bft-bootstrap.sc.
        clue("the participant is admitted") {
          nodes
            .take(3)
            .foreach(
              _.sequencer.topology.participant_synchronizer_permissions.propose(
                synchronizerId,
                member,
                ParticipantPermission.Submission,
                synchronize = None,
              )
            )
          eventually() {
            forAll(nodes)(
              _.sequencer.topology.participant_synchronizer_permissions
                .list(
                  store = TopologyStoreId.Synchronizer(synchronizerId),
                  filterUid = member.filterString,
                ) should not be empty
            )
          }
        }

        // The validator registers the synchronizer with the sequencers of its config and connects
        // the participant, which vets Canton's admin workflows there and pushes its parties.
        clue("the participant joins through its validator's config") {
          aliceValidatorBackend.stop()
          aliceValidatorLocalBackend.startSync()
          val connections =
            participant.synchronizers.config(synchronizerAlias).value.sequencerConnections
          connections.connections.collect { case connection: GrpcSequencerConnection =>
            connection.endpoints
          } should contain theSameElementsAs nodes.map(_.sequencer.sequencerConnection.endpoints)
          // As a validator connects to the global synchronizer.
          connections.sequencerTrustThreshold shouldBe PositiveInt.tryCreate(2)
          connections.sequencerLivenessMargin shouldBe NonNegativeInt.one
          connections.submissionRequestAmplification.toInternal shouldBe
            SubmissionRequestAmplification(
              PositiveInt.tryCreate(2),
              ValidatorAppBackendConfig.DefaultSequencerRequestAmplificationPatience.toInternal,
            )
          participant.synchronizers.list_connected().map(_.synchronizerAlias) should contain(
            synchronizerAlias
          )
        }

        clue("every node grants the participant unlimited traffic") {
          eventually(1.minute) {
            trafficOnEachNode(member).map(_.map(_._1)) shouldBe Seq.fill(nodes.size)(
              Some(NonNegativeLong.maxValue.value)
            )
          }
        }

        // The participant admin API in tests does not allow pings, so the participant submits a
        // topology transaction instead.
        clue("the participant transacts") {
          participant.parties.enable(
            "bft-member",
            synchronizer = Some(synchronizerAlias),
            synchronizeParticipants = Seq(participant),
            synchronize = Some(NonNegativeDuration.ofSeconds(60)),
          )
        }

        clue("the nodes agree on the traffic the participant consumes") {
          eventually(1.minute) {
            val (limit, consumed) = trafficOnEachNode(member).distinct.loneElement.value
            limit shouldBe NonNegativeLong.maxValue.value
            consumed should be > 0L
          }
        }

        clue("stop apps manually to prevent errors from the synchronizer being force stopped") {
          operators.foreach(_.stop())
          participant.synchronizers.disconnect(synchronizerAlias)
        }
      }
    }
  }

  // A node of the synchronizer. Node n uses ports 29n07 to 29n10, see
  // standalone-sync-operator-bft.conf.
  private case class Node(sequencer: SequencerClientReference, mediator: MediatorClientReference)

  private def basePort(n: Int) = 29000 + n * 100

  private def sequencerPublicPort(n: Int) = basePort(n) + 8

  private def node(n: Int)(implicit env: SpliceTestConsoleEnvironment): Node = {
    val base = basePort(n)
    Node(
      new SequencerClientReference(
        env,
        s"syncOperatorBftSequencer$n",
        RemoteSequencerConfig(
          adminApi = FullClientConfig(port = Port.tryCreate(base + 9)),
          publicApi = SequencerApiClientConfig("localhost", Port.tryCreate(sequencerPublicPort(n))),
        ),
      ),
      new MediatorClientReference(
        env,
        s"syncOperatorBftMediator$n",
        RemoteMediatorConfig(adminApi = FullClientConfig(port = Port.tryCreate(base + 7))),
      ),
    )
  }
}
