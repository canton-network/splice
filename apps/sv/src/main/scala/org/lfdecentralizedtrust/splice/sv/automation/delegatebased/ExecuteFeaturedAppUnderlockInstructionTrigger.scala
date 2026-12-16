// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.sv.automation.delegatebased

import com.digitalasset.canton.tracing.TraceContext
import io.opentelemetry.api.trace.Tracer
import org.apache.pekko.stream.Materializer
import org.lfdecentralizedtrust.splice.automation.{
  PollingParallelTaskExecutionTrigger,
  TaskOutcome,
  TaskStale,
  TaskSuccess,
  TriggerContext,
}
import org.lfdecentralizedtrust.splice.codegen.java.splice.amulet.FeaturedAppRight
import org.lfdecentralizedtrust.splice.codegen.java.splice.dso.instruction.FeaturedAppUnderlockInstruction
import org.lfdecentralizedtrust.splice.store.AppStoreWithIngestion.SpliceLedgerConnectionPriority
import org.lfdecentralizedtrust.splice.store.PageLimit
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.DsoRulesConfig
import org.lfdecentralizedtrust.splice.sv.automation.confirmation.FeaturedAppUnderlockStatusUpdateTrigger
import org.lfdecentralizedtrust.splice.sv.store.{FeaturedAppUnderlockConfig, SvDsoStore}

import scala.concurrent.{ExecutionContext, Future}

/** Applies each `FeaturedAppUnderlockInstruction` to a `FeaturedAppRight` of
  * its provider.
  *
  * Instructions whose provider has no right are not sampled: they cannot be
  * executed, and are left for the expiry automation.
  *
  * Instructions that record an underlock are only sampled while underlock
  * enforcement is enabled: executing them fails otherwise, so they are left
  * for the expiry automation. Instructions that record a recovery are always
  * sampled.
  */
class ExecuteFeaturedAppUnderlockInstructionTrigger(
    override protected val context: TriggerContext,
    override protected val svTaskContext: SvTaskBasedTrigger.Context,
)(implicit
    ec: ExecutionContext,
    tracer: Tracer,
    mat: Materializer,
) extends PollingParallelTaskExecutionTrigger[
      SvDsoStore.FeaturedAppUnderlockInstructionWithRight
    ]
    with SvTaskBasedTrigger[
      SvDsoStore.FeaturedAppUnderlockInstructionWithRight
    ] {
  private val store = svTaskContext.dsoStore

  private def enforcementEnabled(config: DsoRulesConfig): Boolean =
    FeaturedAppUnderlockConfig
      .fromDsoRulesConfig(
        config,
        FeaturedAppUnderlockStatusUpdateTrigger.enforcementGateAsOf(context),
      )
      .enforcementEnabled

  // Underlock enforcement was disabled after the task was retrieved
  private def isBlockedByDisabledEnforcement(
      task: SvDsoStore.FeaturedAppUnderlockInstructionWithRight,
      config: DsoRulesConfig,
  ): Boolean =
    task.instruction.payload.underlocked && !enforcementEnabled(config)

  override protected def retrieveTasks()(implicit
      tc: TraceContext
  ): Future[Seq[SvDsoStore.FeaturedAppUnderlockInstructionWithRight]] =
    for {
      dsoRules <- store.getDsoRules()
      tasks <- store.listFeaturedAppUnderlockInstructionSample(
        PageLimit.tryCreate(context.config.parallelism),
        includeSuspensions = enforcementEnabled(dsoRules.payload.config),
      )
    } yield tasks

  override protected def completeTaskAsDsoDelegate(
      task: SvDsoStore.FeaturedAppUnderlockInstructionWithRight,
      controller: String,
  )(implicit
      tc: TraceContext
  ): Future[TaskOutcome] = {
    val instruction = task.instruction.payload
    for {
      dsoRules <- store.getDsoRules()
      outcome <-
        if (isBlockedByDisabledEnforcement(task, dsoRules.payload.config))
          Future.successful(TaskStale)
        else
          svTaskContext
            .connection(SpliceLedgerConnectionPriority.Low)
            .submit(
              Seq(store.key.svParty),
              Seq(store.key.dsoParty),
              dsoRules.exercise(
                _.exerciseDsoRules_ExecuteFeaturedAppUnderlockInstruction(
                  task.instruction.contractId,
                  task.featuredAppRightCid,
                  controller,
                )
              ),
            )
            .noDedup
            .withSynchronizerId(dsoRules.domain)
            .yieldUnit()
            .map(_ =>
              TaskSuccess(
                s"Applied underlock instruction ${task.instruction.contractId} " +
                  s"(underlocked = ${instruction.underlocked}) " +
                  s"to the FeaturedAppRight of ${instruction.provider}"
              )
            )
    } yield outcome
  }

  override protected def isStaleTask(
      task: SvDsoStore.FeaturedAppUnderlockInstructionWithRight
  )(implicit tc: TraceContext): Future[Boolean] =
    for {
      instruction <- store.multiDomainAcsStore.lookupContractById(
        FeaturedAppUnderlockInstruction.COMPANION
      )(task.instruction.contractId)
      featuredAppRight <- store.multiDomainAcsStore.lookupContractById(
        FeaturedAppRight.COMPANION
      )(task.featuredAppRightCid)
      dsoRules <- store.getDsoRules()
    } yield instruction.isEmpty || featuredAppRight.isEmpty ||
      isBlockedByDisabledEnforcement(task, dsoRules.payload.config)
}
