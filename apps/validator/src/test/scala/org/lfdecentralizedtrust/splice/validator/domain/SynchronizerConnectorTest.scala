// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.validator.domain

import com.digitalasset.canton.config.RequireTypes.{NonNegativeInt, Port, PositiveInt}
import com.digitalasset.canton.config.{DbConfig, FullClientConfig}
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
import org.lfdecentralizedtrust.splice.auth.AuthConfig
import org.lfdecentralizedtrust.splice.config.{
  AuthTokenSourceConfig,
  ClientConfigWithAuth,
  ParticipantClientConfig,
}
import org.lfdecentralizedtrust.splice.environment.{ParticipantAdminConnection, RetryFor}
import org.lfdecentralizedtrust.splice.scan.admin.api.client.BftScanConnection
import org.lfdecentralizedtrust.splice.scan.admin.api.client.BftScanConnection.BftScanClientConfig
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
import com.typesafe.config.ConfigFactory
import org.apache.pekko.http.scaladsl.model.Uri
import org.mockito.ArgumentCaptor
import org.scalatest.wordspec.AnyWordSpec

import java.util.concurrent.atomic.AtomicInteger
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
      val serials = 1 to 3
      def sequencerOfSerial(serial: Int) =
        SequencerId(UniqueIdentifier.tryFromProtoPrimitive(s"seq::serial$serial"))

      val participant = mock[ParticipantAdminConnection]
      val lookups = new AtomicInteger(0)
      when(participant.lookupPhysicalSynchronizerId(eqTo(alias))(any[TraceContext]))
        .thenAnswer { (_: SynchronizerAlias) =>
          val serial = lookups.incrementAndGet()
          Future.successful(
            Some(
              PhysicalSynchronizerId(
                synchronizerId,
                NonNegativeInt.tryCreate(serial),
                ProtocolVersion.latest,
              )
            )
          )
        }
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
              serials.map(serial =>
                DsoSequencer(
                  serial.toLong,
                  sequencerOfSerial(serial),
                  s"http://sequencer-serial$serial:5108",
                  "sv1",
                  CantonTimestamp.Epoch.toInstant,
                )
              ),
            )
          )
        )
      )
      when(scan.getAmuletRulesDomain).thenReturn(() => _ => Future.successful(synchronizerId))

      new SynchronizerConnector(
        validatorConfig(alias),
        participant,
        scan,
        testRetryProvider,
        loggerFactory,
      )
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
      val configSerial = registered.getValue.psid.map(_.serial.unwrap)
      val sequencerIds =
        registered.getValue.sequencerConnections.connections.forgetNE.flatMap(_.sequencerId)
      withClue(s"config psid serial $configSerial") {
        sequencerIds shouldBe configSerial.toList.map(sequencerOfSerial)
      }
    }
  }

  private def validatorConfig(alias: SynchronizerAlias): ValidatorAppBackendConfig = {
    val client = ClientConfigWithAuth(
      FullClientConfig(port = Port.tryCreate(5001)),
      AuthTokenSourceConfig.None(),
    )
    ValidatorAppBackendConfig(
      storage = DbConfig.Postgres(ConfigFactory.empty()),
      ledgerApiUser = "validator",
      validatorPartyHint = None,
      validatorWalletUsers = Seq.empty,
      auth = AuthConfig.Hs256Unsafe("audience", "secret"),
      appInstances = Map.empty,
      participantClient = ParticipantClientConfig(client, client),
      scanClient = BftScanClientConfig.TrustSingle(Uri("http://scan:5012")),
      domains = ValidatorSynchronizerConfig(ValidatorDecentralizedSynchronizerConfig(alias)),
      onboarding = None,
      contactPoint = "",
    )
  }
}
