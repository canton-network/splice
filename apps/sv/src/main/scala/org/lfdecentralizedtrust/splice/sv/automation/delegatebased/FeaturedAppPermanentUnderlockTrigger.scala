// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.sv.automation.delegatebased

import org.lfdecentralizedtrust.splice.sv.automation.unavailableparties.UnavailablePartiesGuard
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.tracing.TraceContext
import io.opentelemetry.api.trace.Tracer
import org.apache.pekko.stream.Materializer
import org.lfdecentralizedtrust.splice.automation.*
import org.lfdecentralizedtrust.splice.codegen.java.splice.amulet.FeaturedAppRight
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.DsoRulesConfig
import org.lfdecentralizedtrust.splice.environment.PackageIdResolver
import org.lfdecentralizedtrust.splice.store.AppStoreWithIngestion.SpliceLedgerConnectionPriority
import org.lfdecentralizedtrust.splice.store.UnavailablePartiesStore
import org.lfdecentralizedtrust.splice.sv.config.SvAppBackendConfig
import org.lfdecentralizedtrust.splice.sv.store.{FeaturedAppUnderlockConfig, SvDsoStore}
import org.lfdecentralizedtrust.splice.sv.util.ContractStakeholders
import org.lfdecentralizedtrust.splice.util.FeaturedAppRightUtil

import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.CollectionConverters.*

import FeaturedAppPermanentUnderlockTrigger.{
  Task,
  enforcementEnabledAsOf,
  getStakeholders,
  listArchivableRights,
}

/** Archives suspended `FeaturedAppRight`s whose `underlockPermanentAt` deadline has passed.
  *
  * Archives wait while the `cip-127/enable-featured-app-underlock-enforcement` switch-over has not
  * passed; the suspensions stay. A right whose deadline passed in that time is archived as soon as
  * the switch-over passes.
  */
class FeaturedAppPermanentUnderlockTrigger(
    override protected val svConfig: SvAppBackendConfig,
    override protected val context: TriggerContext,
    override protected val svTaskContext: SvTaskBasedTrigger.Context,
    override protected val unavailablePartiesStore: UnavailablePartiesStore,
)(implicit
    override val ec: ExecutionContext,
    mat: Materializer,
    tracer: Tracer,
) extends BatchedMultiDomainExpiredContractTrigger.Template[
      FeaturedAppRight.ContractId,
      FeaturedAppRight,
    ](
      svTaskContext.dsoStore.multiDomainAcsStore,
      svConfig.delegatelessAutomationFeaturedAppPermanentUnderlockBatchSize,
      listArchivableRights(svTaskContext.dsoStore, unavailablePartiesStore),
      FeaturedAppRight.COMPANION,
      svTaskContext.vettingLookupService,
      PackageIdResolver.Package.SpliceAmulet,
      getStakeholders,
    )
    with SvTaskBasedTrigger[Task]
    with UnavailablePartiesGuard {
  private val store = svTaskContext.dsoStore

  /** `DsoRules_EnforceFeaturedAppPermanentUnderlock` fails while enforcement is disabled. The task list
    * is already empty then; these checks cover enforcement being disabled after the batch was listed.
    * The check here comes before the batch splitting, which reports every outcome as a success.
    */
  override def completeTaskAsDsoDelegate(task: Task, controller: String)(implicit
      tc: TraceContext
  ): Future[TaskOutcome] =
    store.getDsoRules().flatMap { dsoRules =>
      if (isBlockedByDisabledEnforcement(task, dsoRules.payload.config))
        Future.successful(TaskStale)
      else
        completeExpiryBatchWithSplitting(task, getStakeholders)(archiveRights(_, controller))
    }

  private def isBlockedByDisabledEnforcement(task: Task, config: DsoRulesConfig)(implicit
      tc: TraceContext
  ): Boolean = {
    val blocked = !enforcementEnabledAsOf(config, task.readyAt)
    if (blocked)
      logger.info(
        s"Skipped ${task.work.expiredContracts.size} featured app rights: underlock enforcement is disabled"
      )
    blocked
  }

  // Rechecks the gate on the DsoRules that the archives are submitted with.
  private def archiveRights(task: Task, controller: String)(implicit
      tc: TraceContext
  ): Future[TaskOutcome] = {
    val rights = task.work.expiredContracts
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
              update = rights.flatMap(right =>
                dsoRules
                  .exercise(
                    _.exerciseDsoRules_EnforceFeaturedAppPermanentUnderlock(
                      right.contractId,
                      controller,
                    )
                  )
                  .update
                  .commands()
                  .asScala
                  .toSeq
              ),
            )
            .noDedup
            .withSynchronizerId(dsoRules.domain)
            .yieldUnit()
            .map(_ =>
              TaskSuccess(
                s"archived ${rights.size} featured app rights past their underlock deadline"
              )
            )
    } yield outcome
  }
}

object FeaturedAppPermanentUnderlockTrigger extends ContractStakeholders[FeaturedAppRight] {
  type Task =
    ScheduledTaskTrigger.ReadyTask[
      BatchedMultiDomainExpiredContractTrigger.Batch[FeaturedAppRight.ContractId, FeaturedAppRight]
    ]

  override def informees(payload: FeaturedAppRight): Seq[String] =
    if (FeaturedAppRightUtil.providerIsObserver(payload)) Seq(payload.provider) else Seq.empty

  override def dso(payload: FeaturedAppRight): String = payload.dso

  def enforcementEnabledAsOf(config: DsoRulesConfig, asOf: CantonTimestamp): Boolean =
    FeaturedAppUnderlockConfig.fromDsoRulesConfig(config, asOf).enforcementEnabled

  /** The rights past their underlock deadline, or none while underlock enforcement is disabled as of
    * `now`. `ScheduledTaskTrigger` passes `now - clockSkewAutomationDelay`, so the check in Daml on
    * ledger time also passes.
    */
  def listArchivableRights(
      store: SvDsoStore,
      unavailablePartiesStore: UnavailablePartiesStore,
  )(implicit ec: ExecutionContext): BatchedMultiDomainExpiredContractTrigger.ListExpiredContracts[
    FeaturedAppRight.ContractId,
    FeaturedAppRight,
  ] = {
    val listPastDeadline =
      store.listFeaturedAppRightsPastUnderlockDeadline(Some(unavailablePartiesStore))
    (now, limit) =>
      tc =>
        store
          .getDsoRules()(tc)
          .flatMap { dsoRules =>
            if (enforcementEnabledAsOf(dsoRules.payload.config, now))
              listPastDeadline(now, limit)(tc)
            else Future.successful(Seq.empty)
          }
  }
}
