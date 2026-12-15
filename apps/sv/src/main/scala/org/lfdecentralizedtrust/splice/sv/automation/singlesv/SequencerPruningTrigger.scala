// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.sv.automation.singlesv

import com.daml.grpc.adapter.ExecutionSequencerFactory
import org.lfdecentralizedtrust.splice.automation.{SequencerPruningTriggerBase, TriggerContext}
import org.lfdecentralizedtrust.splice.environment.{
  MediatorAdminConnection,
  ParticipantAdminConnection,
  SequencerAdminConnection,
}
import org.lfdecentralizedtrust.splice.sv.store.SvDsoStore
import com.digitalasset.canton.config.NonNegativeFiniteDuration
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.time.Clock
import com.digitalasset.canton.tracing.TraceContext
import com.digitalasset.canton.topology.Member
import com.digitalasset.canton.util.ShowUtil.*
import io.opentelemetry.api.trace.Tracer
import org.apache.pekko.stream.Materializer
import org.lfdecentralizedtrust.splice.admin.api.client.GrpcClientMetrics
import org.lfdecentralizedtrust.splice.scan.mediator.MediatorVerdictsClient

import scala.concurrent.{ExecutionContextExecutor, Future}

/** A trigger to periodically call the sequencer pruning command
  */
class SequencerPruningTrigger(
    override protected val context: TriggerContext,
    store: SvDsoStore,
    sequencerAdminConnection: SequencerAdminConnection,
    mediatorAdminConnection: MediatorAdminConnection,
    clock: Clock,
    retentionPeriod: NonNegativeFiniteDuration,
    pruningSafetyCheckPercentage: Double,
    participantAdminConnection: ParticipantAdminConnection,
    grpcClientMetrics: GrpcClientMetrics,
)(implicit
    override val ec: ExecutionContextExecutor,
    override val tracer: Tracer,
    mat: Materializer,
    esf: ExecutionSequencerFactory,
) extends SequencerPruningTriggerBase(retentionPeriod) {

  private lazy val currentMediatorClient =
    new MediatorVerdictsClient(
      mediatorAdminConnection.config,
      this,
      grpcClientMetrics,
      loggerFactory,
    )(ec, esf)

  private val startedAt = clock.now

  override protected def sequencerToPrune()(implicit
      tc: TraceContext
  ): Future[SequencerAdminConnection] = Future.successful(sequencerAdminConnection)

  override protected def readyToPrune(sequencer: SequencerAdminConnection)(implicit
      traceContext: TraceContext
  ): Future[Boolean] =
    for {
      synchronizerId <- sequencer.getStatus.map(_.trySuccess.synchronizerId)
      // while sequencer pruning status does have a `now` timestamp that one is
      // just wallclock so doesn't work properly with backup/restore and similar stuff.
      // Therefore we just use the last ingested record time as an approximation of the latest time.
      // TODO(DACH-NY/cn-test-failures#8065) Remove once Canton transfers safe pruning timestamps on LSU.
      highestRecordTimeO = store.multiDomainAcsStore.lastIngestedRecordTimes
        .get(synchronizerId.logical)
      lowestRecordTimeO <- currentMediatorClient.earliestUnprunedRecordTime()
      _ = SequencerPruningTrigger
        .unprunedSpanHours(lowestRecordTimeO, highestRecordTimeO)
        .foreach(pruningMetrics.unprunedSpanHours.updateValue(_))
      ready <- (lowestRecordTimeO, highestRecordTimeO) match {
        case (Some(min), Some(max))
            if (max - min).compareTo((retentionPeriod * pruningSafetyCheckPercentage).asJava) > 0 =>
          store.getDsoRulesWithSvNodeState(store.key.svParty).map { rulesAndState =>
            val dsoRulesActiveSequencerConfig = rulesAndState.lookupActiveSequencerIdConfigFor(
              rulesAndState.dsoRules.domain,
              clock.now.toInstant,
            )
            if (dsoRulesActiveSequencerConfig.isEmpty)
              logger.debug(
                show"Member info or sequencer info not (yet) published to DsoRules for our own party ${store.key.svParty}, skipping"
              )
            dsoRulesActiveSequencerConfig.nonEmpty
          }
        case (_, None) if SequencerPruningTrigger.startupGracePeriodIsOver(startedAt, clock.now) =>
          logger.warn(
            s"Not pruning the sequencer: this SV app has not ingested a record time of synchronizer ${synchronizerId.logical} since it started at $startedAt, so the latest record time is unknown"
          )
          Future.successful(false)
        case _ =>
          logger.debug(
            s"Synchronizer does not yet have $retentionPeriod of data, record time range: ${lowestRecordTimeO}, ${highestRecordTimeO}"
          )
          Future.successful(false)
      }
    } yield ready

  override protected def ownMembers(members: Seq[Member])(implicit
      traceContext: TraceContext
  ): Future[Seq[Member]] = for {
    participantId <- participantAdminConnection.getParticipantId()
    mediatorId <- mediatorAdminConnection.getMediatorId
    sequencerId <- sequencerAdminConnection.getSequencerId
  } yield members.filter(m =>
    Seq[Member](participantId.member, mediatorId.member, sequencerId.member).contains(m)
  )
}

private object SequencerPruningTrigger {
  val startupGracePeriod: java.time.Duration = java.time.Duration.ofMinutes(5)

  def unprunedSpanHours(
      lowestRecordTime: Option[CantonTimestamp],
      highestRecordTime: Option[CantonTimestamp],
  ): Option[Long] =
    for {
      lowest <- lowestRecordTime
      highest <- highestRecordTime
    } yield (highest - lowest).toHours

  def startupGracePeriodIsOver(startedAt: CantonTimestamp, now: CantonTimestamp): Boolean =
    (now - startedAt).compareTo(startupGracePeriod) > 0
}
