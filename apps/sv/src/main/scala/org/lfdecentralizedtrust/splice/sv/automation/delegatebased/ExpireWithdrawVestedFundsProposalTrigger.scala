// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.sv.automation.delegatebased

import org.lfdecentralizedtrust.splice.sv.automation.unavailableparties.UnavailablePartiesGuard
import com.digitalasset.canton.tracing.TraceContext
import io.opentelemetry.api.trace.Tracer
import org.apache.pekko.stream.Materializer
import org.lfdecentralizedtrust.splice.automation.*
import org.lfdecentralizedtrust.splice.codegen.java.splice.governancelock.withdraw as withdrawCodegen
import org.lfdecentralizedtrust.splice.environment.PackageIdResolver
import org.lfdecentralizedtrust.splice.store.AppStoreWithIngestion.SpliceLedgerConnectionPriority
import org.lfdecentralizedtrust.splice.store.UnavailablePartiesStore
import org.lfdecentralizedtrust.splice.sv.config.SvAppBackendConfig
import org.lfdecentralizedtrust.splice.sv.util.ContractStakeholders
import org.lfdecentralizedtrust.splice.util.GovernanceLockUtil

import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.CollectionConverters.*

import ExpireWithdrawVestedFundsProposalTrigger.{Proposal, ProposalCid, Task, getStakeholders}

/** Garbage-collects expired `WithdrawVestedFundsProposal`s. */
class ExpireWithdrawVestedFundsProposalTrigger(
    override protected val svConfig: SvAppBackendConfig,
    override protected val context: TriggerContext,
    override protected val svTaskContext: SvTaskBasedTrigger.Context,
    override protected val unavailablePartiesStore: UnavailablePartiesStore,
)(implicit
    override val ec: ExecutionContext,
    mat: Materializer,
    tracer: Tracer,
) extends BatchedMultiDomainExpiredContractTrigger.Template[ProposalCid, Proposal](
      svTaskContext.dsoStore.multiDomainAcsStore,
      svConfig.delegatelessAutomationExpiredWithdrawVestedFundsProposalBatchSize,
      svTaskContext.dsoStore.listExpiredWithdrawVestedFundsProposals(Some(unavailablePartiesStore)),
      withdrawCodegen.WithdrawVestedFundsProposal.COMPANION,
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
    completeUnlessAmuletVersionIgnored(
      task.work.vettedVersion.toString,
      task.work.stakeholders,
      unprocessed = task.work.expiredContracts.length,
      ignoreUnresponsiveParties = true,
    )(completeExpiryTaskAsDsoDelegate(task, controller))

  private def completeExpiryTaskAsDsoDelegate(task: Task, controller: String)(implicit
      tc: TraceContext
  ): Future[TaskOutcome] = {
    val expiredProposals = task.work.expiredContracts
    for {
      dsoRules <- store.getDsoRules()
      cmds = expiredProposals.flatMap(co =>
        dsoRules
          .exercise(_.exerciseDsoRules_WithdrawVestedFunds_DsoExpire(co.contractId, controller))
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
    } yield TaskSuccess(s"archived ${expiredProposals.size} expired withdrawal proposals")
  }
}

object ExpireWithdrawVestedFundsProposalTrigger
    extends ContractStakeholders[withdrawCodegen.WithdrawVestedFundsProposal] {
  private type ProposalCid = withdrawCodegen.WithdrawVestedFundsProposal.ContractId
  private type Proposal = withdrawCodegen.WithdrawVestedFundsProposal

  type Task =
    ScheduledTaskTrigger.ReadyTask[
      BatchedMultiDomainExpiredContractTrigger.Batch[ProposalCid, Proposal]
    ]

  override def informees(payload: withdrawCodegen.WithdrawVestedFundsProposal): Seq[String] =
    GovernanceLockUtil.withdrawInformees(payload)

  override def dso(payload: withdrawCodegen.WithdrawVestedFundsProposal): String =
    payload.specification.dso
}
