// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.validator.domain

import com.digitalasset.canton.config.RequireTypes.{NonNegativeInt, PositiveInt}
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.participant.synchronizer.SynchronizerConnectionConfig
import com.digitalasset.canton.sequencing.{
  SequencerConnectionPenaltyConfig,
  SequencerConnectionPoolDelays,
  SequencerConnections,
  SubmissionRequestAmplification,
  SubscriptionLivenessLimits,
}
import com.digitalasset.canton.time.SimClock
import com.digitalasset.canton.topology.{
  PhysicalSynchronizerId,
  SequencerId,
  SynchronizerId,
  UniqueIdentifier,
}
import com.digitalasset.canton.tracing.TraceContext
import com.digitalasset.canton.version.ProtocolVersion
import com.digitalasset.canton.{BaseTest, HasExecutionContext, SynchronizerAlias}
import com.digitalasset.nonempty.NonEmpty
import org.lfdecentralizedtrust.splice.config.SpliceParametersConfig
import org.lfdecentralizedtrust.splice.environment.{ParticipantAdminConnection, RetryFor}
import org.lfdecentralizedtrust.splice.scan.admin.api.client.BftScanConnection
import org.lfdecentralizedtrust.splice.scan.admin.api.client.commands.HttpScanAppClient.{
  DomainSequencers,
  DsoSequencer,
}
import org.lfdecentralizedtrust.splice.test.HasRetryProvider
import org.lfdecentralizedtrust.splice.validator.config.{
  ValidatorAppBackendConfig,
  ValidatorDecentralizedSynchronizerConfig,
  ValidatorSynchronizerConfig,
}
import org.mockito.ArgumentCaptor
import org.scalatest.wordspec.AnyWordSpec

import scala.concurrent.Future

class SynchronizerConnectorTest
    extends AnyWordSpec
    with BaseTest
    with HasExecutionContext
    with HasRetryProvider {

  private val now = CantonTimestamp.Epoch.plusSeconds(100)
  private val sequencer1Id = SequencerId(UniqueIdentifier.tryFromProtoPrimitive("seq::1"))
  private val sequencer2Id = SequencerId(UniqueIdentifier.tryFromProtoPrimitive("seq::2"))

  private def dsoSequencer(
      id: SequencerId,
      url: String,
      availableAfter: CantonTimestamp,
      svName: String,
  ) =
    DsoSequencer(0, id, url, svName, availableAfter.toInstant)

  "extractValidConnections" should {
    "expect each connection to be on the sequencer published for its url" in {
      val connections = SynchronizerConnector.extractValidConnections(
        Seq(
          dsoSequencer(sequencer1Id, "http://sequencer1:5008", CantonTimestamp.Epoch, "sv1"),
          dsoSequencer(sequencer2Id, "http://sequencer2:5008", CantonTimestamp.Epoch, "sv2"),
        ),
        now,
      )
      connections.map(connection =>
        (connection.sequencerAlias.unwrap, connection.sequencerId)
      ) shouldBe Seq(
        sequencer1Id.toProtoPrimitive -> Some(sequencer1Id),
        sequencer2Id.toProtoPrimitive -> Some(sequencer2Id),
      )
    }

    "skip sequencers without url or not yet available" in {
      val connections = SynchronizerConnector.extractValidConnections(
        Seq(
          dsoSequencer(sequencer1Id, "", CantonTimestamp.Epoch, "sv1"),
          dsoSequencer(sequencer2Id, "http://sequencer2:5008", now.plusSeconds(1), "sv2"),
        ),
        now,
      )
      connections shouldBe empty
    }

    "keep a connection per SV with a distinct alias when several SVs publish the same sequencer id" in {
      val connections = SynchronizerConnector.extractValidConnections(
        Seq(
          dsoSequencer(sequencer1Id, "http://sequencer1:5008", CantonTimestamp.Epoch, "sv1"),
          dsoSequencer(sequencer2Id, "http://sequencer2:5008", CantonTimestamp.Epoch, "sv2"),
          dsoSequencer(sequencer1Id, "http://attacker:5008", CantonTimestamp.Epoch, "sv3"),
        ),
        now,
      )
      connections.map(connection =>
        (connection.sequencerAlias.unwrap, connection.sequencerId)
      ) shouldBe Seq(
        s"${sequencer1Id.toProtoPrimitive}-sv1" -> Some(sequencer1Id),
        sequencer2Id.toProtoPrimitive -> Some(sequencer2Id),
        s"${sequencer1Id.toProtoPrimitive}-sv3" -> Some(sequencer1Id),
      )
      SequencerConnections.many(
        NonEmpty.from(connections).value,
        PositiveInt.tryCreate(2),
        NonNegativeInt.zero,
        SubmissionRequestAmplification.NoAmplification,
        SequencerConnectionPoolDelays.default,
        SubscriptionLivenessLimits.default,
        SequencerConnectionPenaltyConfig.default,
      ) shouldBe a[Right[?, ?]]
    }

    "keep a single connection when several SVs publish the same sequencer id and url" in {
      val connections = SynchronizerConnector.extractValidConnections(
        Seq(
          dsoSequencer(sequencer1Id, "http://sequencer1:5008", CantonTimestamp.Epoch, "sv1"),
          dsoSequencer(sequencer1Id, "http://sequencer1:5008", CantonTimestamp.Epoch, "sv2"),
        ),
        now,
      )
      connections.map(connection =>
        (connection.sequencerAlias.unwrap, connection.sequencerId)
      ) shouldBe Seq(sequencer1Id.toProtoPrimitive -> Some(sequencer1Id))
    }
  }

  "ensureDecentralizedSynchronizerRegisteredAndConnectedWithCurrentConfig" should {
    "take the sequencers and the physical synchronizer id of the config from one lookup" in {
      val alias = SynchronizerAlias.tryCreate("global")
      val synchronizerId = SynchronizerId(UniqueIdentifier.tryFromProtoPrimitive("global::test"))
      def psid(serial: Int) =
        PhysicalSynchronizerId(
          synchronizerId,
          NonNegativeInt.tryCreate(serial),
          ProtocolVersion.latest,
        )
      val oldSequencer = SequencerId(UniqueIdentifier.tryFromProtoPrimitive("seq::old"))
      val newSequencer = SequencerId(UniqueIdentifier.tryFromProtoPrimitive("seq::new"))

      val config = mock[ValidatorAppBackendConfig]
      when(config.domains).thenReturn(
        ValidatorSynchronizerConfig(ValidatorDecentralizedSynchronizerConfig(alias))
      )
      when(config.parameters).thenReturn(SpliceParametersConfig())
      when(config.sequencerRequestAmplificationPatience)
        .thenReturn(ValidatorAppBackendConfig.DefaultSequencerRequestAmplificationPatience)
      when(config.sequencerConnectionPoolDelays)
        .thenReturn(
          com.digitalasset.canton.admin.api.client.data.SequencerConnectionPoolDelays.default
        )
      when(config.subscriptionLivenessLimits)
        .thenReturn(
          com.digitalasset.canton.admin.api.client.data.SubscriptionLivenessLimits.default
        )
      when(config.timeTrackerMinObservationDuration)
        .thenReturn(com.digitalasset.canton.config.NonNegativeFiniteDuration.ofMinutes(30))
      when(config.timeTrackerObservationLatency)
        .thenReturn(com.digitalasset.canton.config.NonNegativeFiniteDuration.ofSeconds(10))

      val participant = mock[ParticipantAdminConnection]
      when(participant.lookupPhysicalSynchronizerId(eqTo(alias))(any[TraceContext]))
        .thenReturn(Future.successful(Some(psid(0))), Future.successful(Some(psid(2))))
      when(
        participant.ensureSynchronizerRegisteredAndConnected(
          any[SynchronizerConnectionConfig],
          any[Boolean],
          any[Boolean],
          any[RetryFor],
        )(any[TraceContext])
      ).thenReturn(Future.unit)

      val scan = mock[BftScanConnection]
      when(scan.listDsoSequencers()(any[TraceContext])).thenReturn(
        Future.successful(
          Seq(
            DomainSequencers(
              synchronizerId,
              Seq(
                DsoSequencer(
                  0,
                  oldSequencer,
                  "http://old:5108",
                  "sv1",
                  CantonTimestamp.Epoch.toInstant,
                ),
                DsoSequencer(
                  2,
                  newSequencer,
                  "http://new:27108",
                  "sv1",
                  CantonTimestamp.Epoch.toInstant,
                ),
              ),
            )
          )
        )
      )
      when(scan.getAmuletRulesDomain).thenReturn(() => _ => Future.successful(synchronizerId))

      new SynchronizerConnector(config, participant, scan, testRetryProvider, loggerFactory)
        .ensureDecentralizedSynchronizerRegisteredAndConnectedWithCurrentConfig(
          new SimClock(now, loggerFactory)
        )
        .futureValue

      val registered: ArgumentCaptor[SynchronizerConnectionConfig] =
        ArgumentCaptor.forClass(classOf[SynchronizerConnectionConfig])
      verify(participant).ensureSynchronizerRegisteredAndConnected(
        registered.capture(),
        any[Boolean],
        any[Boolean],
        any[RetryFor],
      )(any[TraceContext])
      val sequencerIds =
        registered.getValue.sequencerConnections.connections.forgetNE.flatMap(_.sequencerId)
      (registered.getValue.psid, sequencerIds) shouldBe (Some(psid(0)), Seq(oldSequencer))
    }
  }
}
