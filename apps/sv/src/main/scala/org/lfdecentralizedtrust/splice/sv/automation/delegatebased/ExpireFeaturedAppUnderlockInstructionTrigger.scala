// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.sv.automation.delegatebased

import org.lfdecentralizedtrust.splice.sv.automation.confirmation.FeaturedAppUnderlockStatusUpdateTrigger
import org.lfdecentralizedtrust.splice.sv.automation.unavailableparties.UnavailablePartiesGuard
import com.digitalasset.canton.tracing.TraceContext
import io.opentelemetry.api.trace.Tracer
import org.apache.pekko.stream.Materializer
import org.lfdecentralizedtrust.splice.automation.*
import org.lfdecentralizedtrust.splice.codegen.java.splice.dso.instruction.FeaturedAppUnderlockInstruction
import org.lfdecentralizedtrust.splice.environment.PackageIdResolver
import org.lfdecentralizedtrust.splice.store.AppStoreWithIngestion.SpliceLedgerConnectionPriority
import org.lfdecentralizedtrust.splice.store.UnavailablePartiesStore
import org.lfdecentralizedtrust.splice.sv.config.SvAppBackendConfig
import org.lfdecentralizedtrust.splice.sv.store.FeaturedAppUnderlockConfig
import org.lfdecentralizedtrust.splice.sv.util.ContractStakeholders

import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.CollectionConverters.*

import ExpireFeaturedAppUnderlockInstructionTrigger.{Task, getStakeholders}

/** Archives the `FeaturedAppUnderlockInstruction`s past their `expiresAt`.
  *
  * An expired instruction could not be executed for its whole lifetime, so
  * each expiry is logged as a warning. The exception is a suspension that the
  * enforcement switch-over blocks: it is expected to expire, so its expiry is
  * logged at INFO. If the provider is still underlocked, then the status
  * update automation votes again.
  */
class ExpireFeaturedAppUnderlockInstructionTrigger(
    override protected val svConfig: SvAppBackendConfig,
    override protected val context: TriggerContext,
    override protected val svTaskContext: SvTaskBasedTrigger.Context,
    override protected val unavailablePartiesStore: UnavailablePartiesStore,
)(implicit
    override val ec: ExecutionContext,
    mat: Materializer,
    tracer: Tracer,
) extends BatchedMultiDomainExpiredContractTrigger.Template[
      FeaturedAppUnderlockInstruction.ContractId,
      FeaturedAppUnderlockInstruction,
    ](
      svTaskContext.dsoStore.multiDomainAcsStore,
      svConfig.delegatelessAutomationExpiredFeaturedAppUnderlockInstructionBatchSize,
      svTaskContext.dsoStore.listExpiredFeaturedAppUnderlockInstructions,
      FeaturedAppUnderlockInstruction.COMPANION,
      svTaskContext.vettingLookupService,
      PackageIdResolver.Package.SpliceAmulet,
      getStakeholders,
    )
    with SvTaskBasedTrigger[Task]
    with UnavailablePartiesGuard {
  private val store = svTaskContext.dsoStore

  override def completeTaskAsDsoDelegate(task: Task, controller: String)(implicit
      tc: TraceContext
  ): Future[TaskOutcome] =
    completeExpiryBatchWithSplitting(task, getStakeholders)(
      expireInstructions(_, controller)
    )

  private def expireInstructions(task: Task, controller: String)(implicit
      tc: TraceContext
  ): Future[TaskOutcome] = {
    val instructions = task.work.expiredContracts
    for {
      dsoRules <- store.getDsoRules()
      cmds = instructions.flatMap(instruction =>
        dsoRules
          .exercise(
            _.exerciseDsoRules_ExpireFeaturedAppUnderlockInstruction(
              instruction.contractId,
              controller,
            )
          )
          .update
          .commands()
          .asScala
          .toSeq
      )
      _ <- svTaskContext
        .connection(SpliceLedgerConnectionPriority.Low)
        .submit(
          Seq(store.key.svParty),
          Seq(store.key.dsoParty),
          update = cmds,
        )
        .noDedup
        .withSynchronizerId(dsoRules.domain)
        .yieldUnit()
    } yield {
      val enforcementEnabled = FeaturedAppUnderlockConfig
        .fromDsoRulesConfig(
          dsoRules.payload.config,
          FeaturedAppUnderlockStatusUpdateTrigger.enforcementGateAsOf(context),
        )
        .enforcementEnabled
      instructions.foreach { instruction =>
        val msg = "Expired FeaturedAppUnderlockInstruction " +
          s"${instruction.contractId.contractId} " +
          s"for provider ${instruction.payload.provider}"
        if (instruction.payload.underlocked && !enforcementEnabled)
          logger.info(s"$msg, blocked by the underlock enforcement switch-over")
        else logger.warn(msg)
      }
      TaskSuccess(s"expired ${instructions.size} underlock instructions")
    }
  }
}

object ExpireFeaturedAppUnderlockInstructionTrigger
    extends ContractStakeholders[FeaturedAppUnderlockInstruction] {
  type Task =
    ScheduledTaskTrigger.ReadyTask[
      BatchedMultiDomainExpiredContractTrigger.Batch[
        FeaturedAppUnderlockInstruction.ContractId,
        FeaturedAppUnderlockInstruction,
      ]
    ]

  // The DSO party is the only stakeholder.
  override def informees(
      payload: FeaturedAppUnderlockInstruction
  ): Seq[String] =
    Seq.empty

  override def dso(payload: FeaturedAppUnderlockInstruction): String =
    payload.dso
}
