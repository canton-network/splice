// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.sv.onboarding

import com.digitalasset.canton.BaseTest
import com.digitalasset.canton.admin.api.client.data.{
  NodeStatus,
  SequencerAdminStatus,
  SequencerHealthStatus,
  SequencerStatus,
  TopologyQueueStatus,
}
import com.digitalasset.canton.config.RequireTypes.NonNegativeInt
import com.digitalasset.canton.time.Clock
import com.digitalasset.canton.topology.{
  PartyId,
  PhysicalSynchronizerId,
  SynchronizerId,
  UniqueIdentifier,
}
import com.digitalasset.canton.tracing.TraceContext
import com.digitalasset.canton.version.{ProtocolVersion, ReleaseVersion}
import io.grpc.Status
import org.lfdecentralizedtrust.splice.environment.{
  RetryFor,
  PackageVersionSupport,
  SequencerAdminConnection,
  SpliceLedgerConnection,
}
import org.lfdecentralizedtrust.splice.environment.SynchronizerNode.LocalSynchronizerNodes
import org.apache.pekko.http.scaladsl.model.Uri
import org.lfdecentralizedtrust.splice.codegen.java.splice.dso.decentralizedsynchronizer.PhysicalSynchronizerNodeConfig
import org.lfdecentralizedtrust.splice.sv.LocalSynchronizerNode
import org.lfdecentralizedtrust.splice.sv.config.SvScanConfig
import org.lfdecentralizedtrust.splice.sv.onboarding.SynchronizerNodeReconciler.SynchronizerNodeState
import org.lfdecentralizedtrust.splice.sv.store.{SvDsoStore, SvStore}
import org.lfdecentralizedtrust.splice.test.HasRetryProvider
import org.scalatest.wordspec.AnyWordSpec

import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future
import scala.jdk.OptionConverters.RichOptional

class SynchronizerNodeReconcilerTest extends AnyWordSpec with BaseTest with HasRetryProvider {

  private val currentSerial = 1
  private val legacySerial = 0
  private val currentUrl = "https://sequencer-1.sv.example.com"
  private val legacyUrl = "https://sequencer-0.sv.example.com"

  private val dsoStore = mock[SvDsoStore]
  when(dsoStore.key).thenReturn(
    SvStore.Key(
      PartyId(UniqueIdentifier.tryFromProtoPrimitive("sv::1")),
      PartyId(UniqueIdentifier.tryFromProtoPrimitive("dso::1")),
    )
  )

  private val reconciler = new SynchronizerNodeReconciler(
    dsoStore,
    mock[SpliceLedgerConnection],
    mock[Clock],
    testRetryProvider,
    loggerFactory,
    SvScanConfig(Uri("https://scan.sv.example.com"), Uri("http://scan-app:5012")),
    mock[PackageVersionSupport],
  )

  private def physicalSynchronizerId(serial: Int) =
    PhysicalSynchronizerId(
      SynchronizerId(UniqueIdentifier.tryFromProtoPrimitive("synchronizer::test")),
      NonNegativeInt.tryCreate(serial),
      ProtocolVersion.latest,
    )

  private def sequencerStatus(serial: Int) =
    SequencerStatus(
      uid = UniqueIdentifier.tryFromProtoPrimitive("sequencer::test"),
      synchronizerId = physicalSynchronizerId(serial),
      uptime = java.time.Duration.ZERO,
      ports = Map.empty,
      connectedParticipants = Seq.empty,
      connectedMediators = Seq.empty,
      sequencer = SequencerHealthStatus(isActive = true),
      topologyQueue = TopologyQueueStatus(manager = 0, dispatcher = 0, clients = 0),
      admin = SequencerAdminStatus(acceptsAdminChanges = true),
      components = Seq.empty,
      version = ReleaseVersion.current,
      protocolVersion = ProtocolVersion.latest,
    )

  private def node(
      url: String,
      status: NodeStatus[SequencerStatus],
      serial: Future[PhysicalSynchronizerId],
  ): LocalSynchronizerNode = {
    val sequencer = mock[SequencerAdminConnection]
    when(sequencer.getStatusWithoutRetries(any[TraceContext])).thenReturn(Future.successful(status))
    when(sequencer.getPhysicalSynchronizerId()(any[TraceContext])).thenReturn(serial)
    val synchronizerNode = mock[LocalSynchronizerNode]
    when(synchronizerNode.sequencerAdminConnection).thenReturn(sequencer)
    when(synchronizerNode.sequencerExternalPublicUrl).thenReturn(url)
    synchronizerNode
  }

  private def initialized(url: String, serial: Int) =
    node(
      url,
      NodeStatus.Success(sequencerStatus(serial)),
      Future.successful(physicalSynchronizerId(serial)),
    )

  private val noSynchronizerId = Future.failed[PhysicalSynchronizerId](
    Status.UNAVAILABLE
      .withDescription("Sequencer does not have a synchronizer ID in its status response")
      .asRuntimeException()
  )

  private def withLegacy(
      legacy: LocalSynchronizerNode
  ): Future[Option[Map[java.lang.Long, PhysicalSynchronizerNodeConfig]]] =
    reconciler.buildPhysicalSynchronizers(
      LocalSynchronizerNodes(
        current = initialized(currentUrl, currentSerial),
        successor = None,
        legacy = Some(legacy),
        additionalLegacy = Seq.empty,
      ),
      existingState = None,
      SynchronizerNodeState.OnboardedImmediately,
    )

  private def failureStatus(legacy: LocalSynchronizerNode): Status =
    Status.fromThrowable(withLegacy(legacy).failed.futureValue)

  "buildPhysicalSynchronizers" should {
    "publish an initialized legacy sequencer" in {
      withLegacy(initialized(legacyUrl, legacySerial)).futureValue.value.map {
        case (serial, config) => serial.toLong -> config.sequencer.toScala.map(_.url)
      } shouldBe Map(
        legacySerial.toLong -> Some(legacyUrl),
        currentSerial.toLong -> Some(currentUrl),
      )
    }

    "fail without retries on a legacy sequencer that was never initialized" in {
      val neverInitialized =
        node(legacyUrl, NodeStatus.NotInitialized(active = false, None, None), noSynchronizerId)
      val status = loggerFactory.assertLogs(
        Status.fromThrowable(
          testRetryProvider
            .retry(
              RetryFor.WaitingOnInitDependency,
              "build_physical_synchronizers",
              "build the physical synchronizers",
              withLegacy(neverInitialized),
              logger,
            )
            .failed
            .futureValue
        ),
        _.warningMessage should include("failed with a non-retryable error, not retrying"),
      )
      status.getCode shouldBe Status.Code.INVALID_ARGUMENT
      status.getDescription should include(s"sequencer $legacyUrl is configured")
      status.getDescription should include("never initialized")
      verify(neverInitialized.sequencerAdminConnection, times(1))
        .getStatusWithoutRetries(any[TraceContext])
    }

    "fail with a retryable error while the status of a legacy sequencer cannot be read" in {
      val status =
        failureStatus(node(legacyUrl, NodeStatus.Failure("unreachable"), noSynchronizerId))
      status.getCode shouldBe Status.Code.UNAVAILABLE
      status.getDescription should include("does not have a synchronizer ID")
    }
  }
}
