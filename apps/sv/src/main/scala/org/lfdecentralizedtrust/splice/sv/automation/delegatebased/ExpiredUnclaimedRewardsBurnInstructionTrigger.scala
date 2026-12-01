// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.sv.automation.delegatebased

import org.lfdecentralizedtrust.splice.automation.*
import org.lfdecentralizedtrust.splice.codegen.java.splice.dso.instruction.UnclaimedRewardsBurnInstruction
import org.lfdecentralizedtrust.splice.util.AssignedContract
import com.digitalasset.canton.tracing.TraceContext
import io.opentelemetry.api.trace.Tracer
import org.apache.pekko.stream.Materializer
import org.lfdecentralizedtrust.splice.store.AppStoreWithIngestion.SpliceLedgerConnectionPriority

import scala.concurrent.{ExecutionContext, Future}

import ExpiredUnclaimedRewardsBurnInstructionTrigger.Task

class ExpiredUnclaimedRewardsBurnInstructionTrigger(
    override protected val context: TriggerContext,
    override protected val svTaskContext: SvTaskBasedTrigger.Context,
)(implicit
    override val ec: ExecutionContext,
    mat: Materializer,
    tracer: Tracer,
) extends MultiDomainExpiredContractTrigger.Template[
      UnclaimedRewardsBurnInstruction.ContractId,
      UnclaimedRewardsBurnInstruction,
    ](
      svTaskContext.dsoStore.multiDomainAcsStore,
      svTaskContext.dsoStore.listExpiredUnclaimedRewardsBurnInstructions,
      UnclaimedRewardsBurnInstruction.COMPANION,
    )
    with SvTaskBasedTrigger[Task] {

  private val store = svTaskContext.dsoStore

  override protected def completeTaskAsDsoDelegate(task: Task, controller: String)(implicit
      tc: TraceContext
  ): Future[TaskOutcome] =
    for {
      dsoRules <- store.getDsoRules()
      cmd = dsoRules.exercise(
        _.exerciseDsoRules_ExpireUnclaimedRewardsBurnInstruction(
          task.work.contractId,
          controller,
        )
      )
      _ <- svTaskContext
        .connection(SpliceLedgerConnectionPriority.Low)
        .submit(Seq(store.key.svParty), Seq(store.key.dsoParty), cmd)
        .noDedup
        .yieldUnit()
    } yield {
      logger.warn(
        s"Burn instruction ${task.work.contractId} for ${task.work.payload.amount} expired without burning"
      )
      TaskSuccess("archived expired unclaimed rewards burn instruction")
    }
}

object ExpiredUnclaimedRewardsBurnInstructionTrigger {
  type Task = ScheduledTaskTrigger.ReadyTask[
    AssignedContract[
      UnclaimedRewardsBurnInstruction.ContractId,
      UnclaimedRewardsBurnInstruction,
    ]
  ]
}
