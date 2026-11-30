// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.sv.automation.singlesv.onboarding

import cats.implicits.showInterpolator
import com.digitalasset.canton.config.RequireTypes.PositiveInt
import com.digitalasset.canton.logging.TracedLogger
import com.digitalasset.canton.logging.pretty.{Pretty, PrettyPrinting}
import com.digitalasset.canton.topology.{SequencerId, SynchronizerId}
import com.digitalasset.canton.tracing.TraceContext
import io.opentelemetry.api.trace.Tracer
import org.apache.pekko.stream.Materializer
import org.lfdecentralizedtrust.splice.automation.{TaskOutcome, TaskSuccess, TriggerContext}
import org.lfdecentralizedtrust.splice.config.Thresholds
import org.lfdecentralizedtrust.splice.environment.TopologyAdminConnection.TopologySnapshot
import org.lfdecentralizedtrust.splice.environment.TopologyAdminConnection.TopologyTransactionType.AuthorizedState
import org.lfdecentralizedtrust.splice.environment.TopologyAdminConnection.AuthorizedStateChanged
import org.lfdecentralizedtrust.splice.environment.{ParticipantAdminConnection, RetryFor}
import org.lfdecentralizedtrust.splice.store.DsoRulesStore.DsoRulesWithSvNodeStates
import org.lfdecentralizedtrust.splice.sv.automation.singlesv.onboarding.SequencerOnboarding.{
  ConfiguredSequencer,
  SequencerToOnboard,
  SequentialOnboardingDecision,
  nextSequencerToOnboard,
}
import org.lfdecentralizedtrust.splice.sv.automation.singlesv.{
  DsoRulesTopologyStateReconciler,
  SvTopologyStatePollingAndAssignedTrigger,
}
import org.lfdecentralizedtrust.splice.sv.store.SvDsoStore

import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.OptionConverters.RichOptional

class SequencerOnboarding(
    val svDsoStore: SvDsoStore,
    participantAdminConnection: ParticipantAdminConnection,
    enableSequentialSequencerOnboarding: Boolean,
    logger: TracedLogger,
) extends DsoRulesTopologyStateReconciler[SequencerToOnboard] {

  override def diffDsoRulesWithTopology(
      dsoRulesAndState: DsoRulesWithSvNodeStates
  )(implicit tc: TraceContext, ec: ExecutionContext): Future[Seq[SequencerToOnboard]] = {
    val dsoRules = dsoRulesAndState.dsoRules
    participantAdminConnection
      .getSequencerSynchronizerState(dsoRules.domain, TopologySnapshot.Sequenced, AuthorizedState)
      .map { SequencerSynchronizerState =>
        val currentSynchronizerConfigs = dsoRulesAndState.currentSynchronizerNodeConfigs()
        val configuredSequencerIdentities =
          currentSynchronizerConfigs
            .flatMap(config => config.sequencerIdentity.toScala)
            .flatMap(identity =>
              SequencerId
                .fromProtoPrimitive(identity.sequencerId, "sequencerId")
                .fold(
                  error => {
                    logger.warn(s"Failed to parse sequencer id ${identity.sequencerId}. $error")
                    None
                  },
                  sequencerId =>
                    Some(
                      ConfiguredSequencer(
                        sequencerId,
                        onboardingCompleted = identity.availableAfter.isPresent,
                      )
                    ),
                )
            )
        val configuredSequencers = configuredSequencerIdentities.map(_.sequencerId)
        val activeSequencers = SequencerSynchronizerState.mapping.active.forgetNE
        val thresholdToSet =
          Thresholds.sequencerConnectionsSizeThreshold(configuredSequencers.size)

        def thresholdReset(): Seq[SequencerToOnboard] =
          if (thresholdToSet != SequencerSynchronizerState.mapping.threshold) {
            // This case can occur because we reset the threshold at the end of our tests (see ResetSequencerSynchronizerState)
            // We try to add an already onboarded sequencer once more to force a topology tx that would reset the threshold.
            logger.info(
              s"Planning to change sequencer threshold from ${SequencerSynchronizerState.mapping.threshold} to ${thresholdToSet}"
            )
            activeSequencers
              .take(1)
              .map(SequencerToOnboard(dsoRules.domain, _))
          } else Seq()

        if (enableSequentialSequencerOnboarding) {
          nextSequencerToOnboard(configuredSequencerIdentities, activeSequencers) match {
            case SequentialOnboardingDecision.NothingPending =>
              thresholdReset()
            case SequentialOnboardingDecision.WaitForOnboarding(pending, stillOnboarding) =>
              logger.info(
                s"Not adding sequencers $pending yet, waiting for sequencers $stillOnboarding to finish onboarding"
              )
              Seq()
            case SequentialOnboardingDecision.Add(sequencerId) =>
              val sequencerToAdd = SequencerToOnboard(
                dsoRules.domain,
                sequencerId,
                expectedSerial = Some(SequencerSynchronizerState.base.serial),
              )
              logger.info {
                show"Planning to add sequencer $sequencerToAdd (sequential onboarding) to match $dsoRulesAndState"
              }
              Seq(sequencerToAdd)
          }
        } else {
          val sequencersToAdd =
            configuredSequencers
              .filterNot(activeSequencers.contains)
              .map(SequencerToOnboard(dsoRules.domain, _))
          if (sequencersToAdd.nonEmpty) {
            logger.info {
              show"Planning to add sequencers $sequencersToAdd to match $dsoRulesAndState"
            }
            sequencersToAdd
          } else thresholdReset()
        }
      }
  }

  override def reconcileTask(
      task: SequencerToOnboard
  )(implicit
      tc: TraceContext,
      ec: ExecutionContext,
  ): Future[TaskOutcome] = {
    logger.info(show"Adding sequencer $task")
    participantAdminConnection
      .ensureSequencerSynchronizerStateAddition(
        task.synchronizerId,
        task.sequencerId,
        RetryFor.Automation,
        task.expectedSerial,
      )
      .map(_ => TaskSuccess(s"Added sequencer $task"))
      .recover { case AuthorizedStateChanged(serial) =>
        // Only possible with sequential onboarding: another sequencer was added in the meantime,
        // the next polling iteration re-evaluates which sequencer to add next.
        TaskSuccess(
          s"Not adding sequencer $task, the sequencer synchronizer state changed to serial $serial"
        )
      }
  }
}

object SequencerOnboarding {
  case class SequencerToOnboard(
      synchronizerId: SynchronizerId,
      sequencerId: SequencerId,
      // Only set with sequential onboarding: the serial of the SequencerSynchronizerState the decision was based on
      expectedSerial: Option[PositiveInt] = None,
  ) extends PrettyPrinting {

    override def pretty: Pretty[SequencerToOnboard.this.type] = prettyOfClass(
      param("synchronizerId", _.synchronizerId),
      param("sequencerId", _.sequencerId),
      paramIfDefined("expectedSerial", _.expectedSerial),
    )
  }

  /** A sequencer configured in the SvNodeState of an SV.
    * @param onboardingCompleted whether the SV has marked its sequencer as onboarded (set `availableAfter`)
    */
  final case class ConfiguredSequencer(sequencerId: SequencerId, onboardingCompleted: Boolean)

  sealed trait SequentialOnboardingDecision extends Product with Serializable
  object SequentialOnboardingDecision {
    case object NothingPending extends SequentialOnboardingDecision
    final case class Add(sequencerId: SequencerId) extends SequentialOnboardingDecision
    final case class WaitForOnboarding(
        pending: Seq[SequencerId],
        stillOnboarding: Seq[SequencerId],
    ) extends SequentialOnboardingDecision
  }

  /** Decide which sequencer to add next when onboarding sequencers one at a time.
    *
    * A sequencer is only added once all active sequencers configured by an SV have completed onboarding,
    * so that the BFT ordering topology grows by one sequencer per epoch and the new sequencer is connected
    * before the next one is added. Active sequencers that no SV configures are ignored so that they cannot block onboarding.
    * Out of the pending sequencers, the smallest id is picked so that all SVs propose the same topology change.
    */
  def nextSequencerToOnboard(
      configured: Seq[ConfiguredSequencer],
      active: Seq[SequencerId],
  ): SequentialOnboardingDecision = {
    val activeSet = active.toSet
    val pending = configured
      .map(_.sequencerId)
      .distinct
      .filterNot(activeSet.contains)
      .sortBy(_.toProtoPrimitive)
    val stillOnboarding = configured
      .filter(c => activeSet.contains(c.sequencerId) && !c.onboardingCompleted)
      .map(_.sequencerId)
      .distinct
      .sortBy(_.toProtoPrimitive)
    pending.headOption match {
      case None => SequentialOnboardingDecision.NothingPending
      case Some(_) if stillOnboarding.nonEmpty =>
        SequentialOnboardingDecision.WaitForOnboarding(pending, stillOnboarding)
      case Some(next) => SequentialOnboardingDecision.Add(next)
    }
  }
}

/** Onboards a new sequencer to the current global domain topology state.
  * The onboarding only happens if the following conditions are met:
  * - the sequencer is configured in the domain config found in the DsoRules
  * - with `enableSequentialSequencerOnboarding`: all active sequencers have completed onboarding,
  *   and the sequencer is the next one in order (see [[SequencerOnboarding.nextSequencerToOnboard]])
  */
class SvOnboardingSequencerTrigger(
    baseContext: TriggerContext,
    store: SvDsoStore,
    participantAdminConnection: ParticipantAdminConnection,
    enableSequentialSequencerOnboarding: Boolean,
)(implicit
    override val ec: ExecutionContext,
    mat: Materializer,
    tracer: Tracer,
) extends SvTopologyStatePollingAndAssignedTrigger[SequencerToOnboard](
      baseContext,
      store,
      Some(participantAdminConnection),
    ) {

  override val reconciler
      : org.lfdecentralizedtrust.splice.sv.automation.singlesv.onboarding.SequencerOnboarding =
    new SequencerOnboarding(
      store,
      participantAdminConnection,
      enableSequentialSequencerOnboarding,
      logger,
    )

}
