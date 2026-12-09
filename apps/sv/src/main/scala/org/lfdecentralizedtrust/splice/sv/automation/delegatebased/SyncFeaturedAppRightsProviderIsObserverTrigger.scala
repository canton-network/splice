// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.sv.automation.delegatebased

import cats.Monad
import cats.syntax.foldable.*
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.logging.pretty.{Pretty, PrettyPrinting}
import com.digitalasset.canton.topology.PartyId
import com.digitalasset.canton.tracing.TraceContext
import com.digitalasset.canton.util.MonadUtil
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
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.DsoRules
import org.lfdecentralizedtrust.splice.environment.{DarResources, PackageIdResolver}
import org.lfdecentralizedtrust.splice.store.AppStoreWithIngestion.SpliceLedgerConnectionPriority
import org.lfdecentralizedtrust.splice.store.PageLimit
import org.lfdecentralizedtrust.splice.sv.config.SvAppBackendConfig
import org.lfdecentralizedtrust.splice.util.{
  AssignedContract,
  FeaturedAppRightUtil,
  SwitchOverTimes,
}

import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.CollectionConverters.*

import SyncFeaturedAppRightsProviderIsObserverTrigger.*

/** Sync `providerIsObserver` on featured app rights based on
  * `SwitchOverTimes.HideFeaturedAppRightFromProvider`.
  *
  * `providerIsObserver` is only set to `Some False` for providers that vet a splice-amulet version
  * that supports it.
  */
class SyncFeaturedAppRightsProviderIsObserverTrigger(
    svConfig: SvAppBackendConfig,
    override protected val context: TriggerContext,
    override protected val svTaskContext: SvTaskBasedTrigger.Context,
)(implicit
    override val ec: ExecutionContext,
    mat: Materializer,
    tracer: Tracer,
) extends PollingParallelTaskExecutionTrigger[Task]
    with SvTaskBasedTrigger[Task] {
  private val store = svTaskContext.dsoStore
  private val batchSize =
    svConfig.delegatelessAutomationSyncFeaturedAppRightsProviderIsObserverBatchSize

  /** The target `providerIsObserver` value, or `None` if the switch-over time is within
    * `clockSkewAutomationDelay` of now. The Daml choice computes the target from the ledger time,
    * which can be on the other side of the switch-over than our clock within that window.
    */
  private def providerShouldObserve(
      dsoRules: AssignedContract[DsoRules.ContractId, DsoRules]
  ): Option[Boolean] = {
    val now = context.clock.now
    val skew = context.config.clockSkewAutomationDelay.asJava
    def hasSwitchedOverAsOf(asOf: CantonTimestamp) =
      SwitchOverTimes.hasSwitchedOverAsOf(
        asOf,
        dsoRules.payload,
        SwitchOverTimes.HideFeaturedAppRightFromProvider,
      )
    val switchedOverEarliest = hasSwitchedOverAsOf(now.minus(skew))
    val switchedOverLatest = hasSwitchedOverAsOf(now.plus(skew))
    Option.when(switchedOverEarliest == switchedOverLatest)(!switchedOverEarliest)
  }

  // The provider needs a splice-amulet version that has `providerIsObserver`.
  private def providerSupportsSync(right: Right)(implicit tc: TraceContext): Future[Boolean] =
    svTaskContext.vettingLookupService
      .lookupVettingState(
        PartyId.tryFromProtoPrimitive(right.payload.provider),
        PackageIdResolver.Package.SpliceAmulet,
      )
      .map(
        _.exists(version =>
          version >= DarResources.amulet_0_1_27.metadata.version &&
            !svConfig.allIgnoredAmuletVersions.contains(version.toString)
        )
      )

  private def getAndFilterRights()(implicit tc: TraceContext): Future[Seq[Right]] =
    store.getDsoRules().flatMap { dsoRules =>
      providerShouldObserve(dsoRules) match {
        case None => Future.successful(Seq.empty)
        case Some(shouldObserve) =>
          for {
            allRights <- store.listOutOfSyncProviderObservedFeaturedAppRightsSample(
              shouldObserve,
              PageLimit.tryCreate(context.config.parallelism * batchSize),
            )
            filteredRights <- MonadUtil.sequentialTraverseFilter(allRights)(right =>
              providerSupportsSync(right).map(Option.when(_)(right))
            )
          } yield filteredRights
      }
    }

  override protected def retrieveTasks()(implicit tc: TraceContext): Future[Seq[Task]] =
    for {
      syncSupport <- svTaskContext.packageVersionSupport
        .supportsSyncFeaturedAppRightsProviderIsObserver(
          Seq(store.key.svParty, store.key.dsoParty),
          context.clock.now.minus(context.config.clockSkewAutomationDelay.asJava),
        )
      rights <- if (syncSupport.supported) getAndFilterRights() else Future.successful(Seq.empty)
    } yield rights.grouped(batchSize).map(Task(_)).toSeq

  private def isStaleRight(
      right: Right,
      shouldObserve: Boolean,
  )(implicit tc: TraceContext): Future[Boolean] =
    Future
      .successful(FeaturedAppRightUtil.providerIsObserver(right.payload) == shouldObserve)
      .orM(store.multiDomainAcsStore.containsArchived(Seq(right.contractId)))
      .orM(providerSupportsSync(right).map(!_))

  override protected def isStaleTask(task: Task)(implicit tc: TraceContext): Future[Boolean] =
    store
      .getDsoRules()
      .flatMap(dsoRules =>
        providerShouldObserve(dsoRules) match {
          case None => Future.successful(true)
          case Some(shouldObserve) => task.rights.forallM(isStaleRight(_, shouldObserve))
        }
      )

  override protected def completeTaskAsDsoDelegate(task: Task, controller: String)(implicit
      tc: TraceContext
  ): Future[TaskOutcome] =
    for {
      dsoRules <- store.getDsoRules()
      optShouldObserve = providerShouldObserve(dsoRules)
      filteredRights <- optShouldObserve.fold(Future.successful(Seq.empty[Right]))(shouldObserve =>
        MonadUtil.sequentialTraverseFilter(task.rights)(right =>
          isStaleRight(right, shouldObserve).map(stale => Option.when(!stale)(right))
        )
      )
      result <- optShouldObserve match {
        case Some(shouldObserve) if filteredRights.nonEmpty =>
          svTaskContext
            .connection(SpliceLedgerConnectionPriority.Low)
            .submit(
              Seq(store.key.svParty),
              Seq(store.key.dsoParty),
              dsoRules.exercise(
                _.exerciseDsoRules_SyncFeaturedAppRightsProviderIsObserver(
                  filteredRights.map(_.contractId).asJava,
                  controller,
                )
              ),
            )
            .noDedup
            .withSynchronizerId(dsoRules.domain)
            .yieldUnit()
            .map(_ =>
              TaskSuccess(
                s"Synced featured app rights, providerShouldObserve = $shouldObserve: " +
                  filteredRights
                    .map(right => s"${right.contractId} (provider ${right.payload.provider})")
                    .mkString(", ")
              )
            )
        case _ => Future.successful(TaskStale)
      }
    } yield result
}

object SyncFeaturedAppRightsProviderIsObserverTrigger {
  type Right = AssignedContract[FeaturedAppRight.ContractId, FeaturedAppRight]

  final case class Task(rights: Seq[Right]) extends PrettyPrinting {
    override def pretty: Pretty[this.type] = prettyOfClass(param("rights", _.rights))
  }

  // Syntax for lazy boolean-or computations
  final implicit class OrMSyntax[F[_]](private val fBool: F[Boolean]) extends AnyVal {
    final def orM(other: => F[Boolean])(implicit F: Monad[F]): F[Boolean] =
      F.flatMap(fBool)(b => if (b) F.pure(b) else other)
  }
}
