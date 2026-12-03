// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.sv.automation.unavailableparties

import org.lfdecentralizedtrust.splice.sv.automation.delegatebased.SvTaskBasedTrigger
import com.digitalasset.canton.logging.NamedLogging
import com.digitalasset.canton.topology.PartyId
import com.digitalasset.canton.tracing.TraceContext
import io.grpc.StatusRuntimeException
import org.lfdecentralizedtrust.splice.automation.{
  BatchedMultiDomainExpiredContractTrigger,
  ScheduledTaskTrigger,
  TaskOutcome,
  TaskSuccess,
}
import org.lfdecentralizedtrust.splice.store.UnavailablePartiesStore
import org.lfdecentralizedtrust.splice.sv.config.SvAppBackendConfig
import org.lfdecentralizedtrust.splice.sv.metrics.UnavailablePartiesMetrics
import org.lfdecentralizedtrust.splice.util.{AssignedContract, UnresponsiveParties}
import org.lfdecentralizedtrust.splice.environment.PackageIdResolver

import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal

trait UnavailablePartiesGuard extends NamedLogging {
  protected def svConfig: SvAppBackendConfig
  protected def unavailablePartiesStore: UnavailablePartiesStore
  protected def svTaskContext: SvTaskBasedTrigger.Context

  private def metrics: UnavailablePartiesMetrics = svTaskContext.unavailablePartiesMetrics

  private def triggerName: String = getClass.getSimpleName

  // the in-memory store has no backoff and holds the manually ignored parties, which must not be restored
  private def batchSplittingEnabled: Boolean = {
    val features = svConfig.parameters.enabledFeatures
    features.enableVettingFailureBatchSplitting && features.enablePersistedUnavailableParties
  }

  /** Completes the task like [[completeUnlessAmuletVersionIgnored]]. With
    * `enableVettingFailureBatchSplitting` and `enablePersistedUnavailableParties` set, a failing
    * task is instead narrowed to sub-batches of its contracts, isolating vetting failures and
    * marking the parties on the lowest Amulet version of the offending contract as unavailable.
    * In that case the parties are restored by the [[UnavailablePartiesDetector]] for the
    * sub-batches that succeeded only.
    */
  protected def completeWithBatchSplitting[Task, C](
      vettedVersion: String,
      task: Task,
      contracts: Seq[C],
      partiesOf: C => Set[PartyId],
      narrow: (Task, Seq[C]) => Task,
  )(complete: Task => Future[TaskOutcome])(implicit
      ec: ExecutionContext,
      tc: TraceContext,
  ): Future[TaskOutcome] = {
    val stakeholders = contracts.flatMap(partiesOf).toSet
    if (!batchSplittingEnabled)
      completeUnlessAmuletVersionIgnored(
        vettedVersion,
        stakeholders,
        ignoreUnresponsiveParties = true,
        unprocessed = contracts.size,
      )(complete(task))
    else if (amuletVersionIgnored(vettedVersion))
      ignoreAmuletVersion(vettedVersion, stakeholders, contracts.size)
    else
      new UnavailablePartiesDetector(
        party =>
          traceContext =>
            svTaskContext.vettingLookupService.lookupVettingState(
              party,
              PackageIdResolver.Package.SpliceAmulet,
            )(traceContext),
        unavailablePartiesStore,
        svConfig.additionalUnavailablePartiesErrorIds,
        metrics,
        triggerName,
        loggerFactory,
      )
        .processBatch[C](
          contracts,
          partiesOf,
          (subBatch: Seq[C]) => complete(narrow(task, subBatch)).map(_ => ()),
        )
        .map { result =>
          if (result.failedTasks > 0)
            metrics.recordUnproductiveAttempt(triggerName, result.failedTasks)
          TaskSuccess(result.summary)
        }
  }

  protected def completeExpiryBatchWithSplitting[TCid, T](
      task: ScheduledTaskTrigger.ReadyTask[BatchedMultiDomainExpiredContractTrigger.Batch[TCid, T]],
      stakeholdersOf: T => Seq[PartyId],
  )(
      complete: ScheduledTaskTrigger.ReadyTask[
        BatchedMultiDomainExpiredContractTrigger.Batch[TCid, T]
      ] => Future[TaskOutcome]
  )(implicit ec: ExecutionContext, tc: TraceContext): Future[TaskOutcome] =
    completeWithBatchSplitting(
      task.work.vettedVersion.toString,
      task,
      task.work.expiredContracts,
      (c: AssignedContract[TCid, T]) => stakeholdersOf(c.payload).toSet,
      (
          t: ScheduledTaskTrigger.ReadyTask[
            BatchedMultiDomainExpiredContractTrigger.Batch[TCid, T]
          ],
          subBatch: Seq[AssignedContract[TCid, T]],
      ) =>
        t.copy(work =
          t.work.copy(
            expiredContracts = subBatch,
            stakeholders = subBatch.flatMap(c => stakeholdersOf(c.payload)).toSet,
          )
        ),
    )(complete)

  private def amuletVersionIgnored(vettedVersion: String): Boolean =
    svConfig.allIgnoredAmuletVersions.contains(vettedVersion) &&
      svConfig.parameters.enabledFeatures.ignorePartyIdWithIgnoredAmulet

  private def ignoreAmuletVersion(
      vettedVersion: String,
      stakeholders: Set[PartyId],
      unprocessed: Int,
  )(implicit
      ec: ExecutionContext,
      tc: TraceContext,
  ): Future[TaskOutcome] =
    unavailablePartiesStore
      .addParties(stakeholders.toSeq)
      .map { added =>
        val ignoredParties = added.toIgnore
        recordUnproductive(UnavailablePartiesMetrics.VettingError, added.affected, unprocessed)
        TaskSuccess(
          s"Skipped batch with ignored version $vettedVersion: added ${ignoredParties.size} parties to ignore list: $ignoredParties"
        )
      }

  protected def completeUnlessAmuletVersionIgnored(
      vettedVersion: String,
      stakeholders: Set[PartyId],
      ignoreUnresponsiveParties: Boolean,
      unprocessed: Int,
      ignoreVettingFailures: Boolean = false,
  )(task: => Future[TaskOutcome])(implicit
      ec: ExecutionContext,
      tc: TraceContext,
  ): Future[TaskOutcome] =
    if (amuletVersionIgnored(vettedVersion))
      ignoreAmuletVersion(vettedVersion, stakeholders, unprocessed)
    else
      task
        .flatMap(recoverUnavailableParties(stakeholders))
        .recoverWith(recoverUnresponsiveParties(ignoreUnresponsiveParties, unprocessed))
        .recoverWith(recoverVettingFailure(ignoreVettingFailures, stakeholders, unprocessed))

  /** Provisional retry reset: once a submission involving previously unavailable parties
    * succeeds, they are removed from the store so that their backoff starts from the base
    * duration again the next time they become unavailable.
    */
  private def recoverUnavailableParties(
      stakeholders: Set[PartyId]
  )(outcome: TaskOutcome)(implicit
      ec: ExecutionContext,
      tc: TraceContext,
  ): Future[TaskOutcome] =
    outcome match {
      case _: TaskSuccess
          if svConfig.parameters.enabledFeatures.enablePersistedUnavailableParties =>
        unavailablePartiesStore
          .removeParties(stakeholders.toSeq)
          .map { restored =>
            if (restored.nonEmpty)
              logger.info(
                s"Submission succeeded, recovered ${restored.size} unavailable parties: $restored"
              )
            outcome
          }
      case _ => Future.successful(outcome)
    }

  protected def completeWithVettedAmuletVersion(
      stakeholders: Set[PartyId],
      contractIds: Seq[String],
      ignoreUnresponsiveParties: Boolean = true,
      ignoreVettingFailures: Boolean = false,
  )(task: => Future[TaskOutcome])(implicit
      ec: ExecutionContext,
      tc: TraceContext,
  ): Future[TaskOutcome] =
    svTaskContext.vettingLookupService
      .lookupVettingState(stakeholders.toSeq, PackageIdResolver.Package.SpliceAmulet)
      .flatMap {
        case Some(vettedVersion) =>
          completeUnlessAmuletVersionIgnored(
            vettedVersion.toString,
            stakeholders,
            ignoreUnresponsiveParties,
            contractIds.size,
            ignoreVettingFailures,
          )(task)
        case None =>
          ignorePartiesWithoutVettedAmulet(stakeholders, contractIds).map(TaskSuccess(_))
      }

  protected def ignorePartiesWithoutVettedAmulet(
      informees: Set[PartyId],
      contractIds: Seq[String],
  )(implicit ec: ExecutionContext, tc: TraceContext): Future[String] = {
    unavailablePartiesStore
      .addParties(informees.toSeq)
      .map { added =>
        val ignoredParties = added.toIgnore
        recordUnproductive(
          UnavailablePartiesMetrics.VettingError,
          added.affected,
          contractIds.size,
        )
        s"No vetted Amulet version for $contractIds; ignoring ${ignoredParties.size} parties: $ignoredParties"
      }
  }

  private def recoverVettingFailure(
      enabled: Boolean,
      stakeholders: Set[PartyId],
      unprocessed: Int,
  )(implicit
      ec: ExecutionContext,
      tc: TraceContext,
  ): PartialFunction[Throwable, Future[TaskOutcome]] = {
    case NonFatal(e)
        if enabled && batchSplittingEnabled && UnavailablePartiesDetector.VettingFailure
          .matches(e, svConfig.additionalUnavailablePartiesErrorIds) =>
      unavailablePartiesStore
        .addParties(stakeholders.toSeq)
        .map { added =>
          recordUnproductive(UnavailablePartiesMetrics.VettingError, added.affected, unprocessed)
          TaskSuccess(
            s"Task failed with a vetting error, added ${added.toIgnore.size} parties to ignore list: ${added.toIgnore}"
          )
        }
  }

  private def recoverUnresponsiveParties(
      enabled: Boolean,
      unprocessed: Int,
  )(implicit
      ec: ExecutionContext,
      tc: TraceContext,
  ): PartialFunction[Throwable, Future[TaskOutcome]] = {
    case ex: StatusRuntimeException
        if enabled && svConfig.parameters.enabledFeatures.naiveUnresponsivePartiesAutoIgnore =>
      val toIgnore = UnresponsiveParties.fromThrowable(ex).getOrElse(Set.empty)
      if (toIgnore.isEmpty) {
        Future.failed(ex)
      } else {
        unavailablePartiesStore
          .addParties(toIgnore.toSeq)
          .map { added =>
            recordUnproductive(
              UnavailablePartiesMetrics.Unresponsiveness,
              added.affected,
              unprocessed,
            )
            TaskSuccess(
              s"Batch failed due to unresponsive parties, added ${toIgnore.size} to ignore list: $toIgnore"
            )
          }
      }
  }

  private def recordUnproductive(reason: String, excluded: Int, unprocessed: Int): Unit = {
    metrics.recordExclusions(triggerName, reason, excluded)
    metrics.recordUnproductiveAttempt(triggerName, unprocessed)
  }

}
