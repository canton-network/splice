// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.automation

import com.daml.metrics.api.MetricsContext
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.logging.TracedLogger
import com.digitalasset.canton.logging.pretty.{Pretty, PrettyPrinting}
import com.digitalasset.canton.tracing.TraceContext
import io.opentelemetry.api.trace.Tracer
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.{Sink, Source}
import org.lfdecentralizedtrust.splice.automation.{
  PollingParallelTaskExecutionTrigger,
  TaskOutcome,
  TaskSuccess,
  TriggerContext,
}
import org.lfdecentralizedtrust.splice.scan.store.AcsSnapshotStore
import org.lfdecentralizedtrust.splice.scan.store.AcsSnapshotStore.{
  IncrementalAcsSnapshot,
  IncrementalAcsSnapshotTable,
}
import org.lfdecentralizedtrust.splice.scan.store.bulk.AcsSnapshotSeed
import org.lfdecentralizedtrust.splice.scan.store.historystart.HistoryReadiness
import org.lfdecentralizedtrust.splice.store.HistoryMetrics

import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.{ExecutionContext, Future}

class AcsSnapshotSeedTrigger(
    store: AcsSnapshotStore,
    seed: AcsSnapshotSeed,
    seedProgress: AcsSnapshotSeed.Progress,
    historyReadiness: HistoryReadiness,
    protected val context: TriggerContext,
)(implicit
    ec: ExecutionContext,
    override val tracer: Tracer,
    mat: Materializer,
) extends PollingParallelTaskExecutionTrigger[AcsSnapshotSeedTrigger.SeedTask] {

  import AcsSnapshotSeedTrigger.*

  // optimization to avoid constant DB polling
  private val finished = new AtomicBoolean(false)

  private val seedMetrics = new HistoryMetrics(context.metricsFactory)(
    MetricsContext.Empty
  ).AcsSnapshotSeed

  override protected def retrieveTasks()(implicit tc: TraceContext): Future[Seq[SeedTask]] =
    if (finished.get() || !store.updateHistory.isReady) Future.successful(Seq.empty)
    else
      AcsSnapshotSeedTrigger
        .retrieveTasks(
          store.currentMigrationId,
          historyReadiness.acsSnapshotsMayStart(_),
          () => seed.state(),
          () => store.getIncrementalSnapshot(table),
          logger,
        )
        .map {
          case Task.Finished =>
            finished.set(true)
            Seq.empty
          case Task.Wait => Seq.empty
          case Task.Run(task) => Seq(task)
        }

  override protected def completeTask(
      task: SeedTask
  )(implicit tc: TraceContext): Future[TaskOutcome] =
    task match {
      case ResumeSeed(snapshot) =>
        for {
          objectsAlreadyInserted <- seedProgress.objectsInserted(snapshot.targetRecordTime)
          outcome <- insertContracts(snapshot, objectsAlreadyInserted)
        } yield outcome
      case MarkAsSeeded =>
        seedProgress
          .markSeeded(CantonTimestamp.MinValue)
          .map(_ =>
            TaskSuccess(
              "Seeded the ACS snapshots from genesis: they start from the update history loaded from bulk storage"
            )
          )
      case SeedSnapshots(at, migrationId) =>
        for {
          _ <- seedProgress.startSeedingProgress(at)
          snapshot <- store.initializeIncrementalSnapshotForSeed(table, at, migrationId)
          outcome <- insertContracts(snapshot, objectsAlreadyInserted = 0)
        } yield outcome
    }

  /** Inserts the contracts of the bulk ACS snapshot at the snapshot's target
    * record time, skipping its first `objectsAlreadyInserted` objects.
    *
    * Skipping by count is only correct because the objects come in the same
    * order on every attempt: the objects at that time no longer change once
    * the seed starts (they are copied from the peers before it, and nothing
    * writes them afterwards), and `AcsSnapshotSeed.objects` sorts them by
    * their index.
    */
  private def insertContracts(snapshot: IncrementalAcsSnapshot, objectsAlreadyInserted: Int)(
      implicit tc: TraceContext
  ): Future[TaskOutcome] = {
    val at = snapshot.targetRecordTime
    logger.info(s"Seeding ACS snapshot $snapshot skipping $objectsAlreadyInserted objects")
    for {
      objects <- seed.objects(at)
      _ = seedMetrics.objects.updateValue(objects.size)
      _ = seedMetrics.objectsInserted.updateValue(objectsAlreadyInserted)
      inserted <- Source(objects.zipWithIndex.drop(objectsAlreadyInserted))
        .mapAsync(1) { case (objectKey, index) =>
          for {
            inserted <- seed
              .contracts(objectKey)
              .grouped(seed.insertBatchSize.value)
              .mapAsync(1)(store.insertSeedContracts(snapshot, _))
              .runWith(Sink.fold(0)(_ + _))
            _ <- seedProgress.markObjectsInserted(at, index + 1)
          } yield {
            seedMetrics.objectsInserted.updateValue(index + 1)
            inserted
          }
        }
        .runWith(Sink.fold(0)(_ + _))
      _ <- seedProgress.markSeeded(at)
    } yield TaskSuccess(
      s"Seeded the ACS snapshots at $at with $inserted contracts from ${objects.size - objectsAlreadyInserted} of ${objects.size} bulk storage objects"
    )
  }

  /** Skips every task once the snapshots are seeded, and a task whose view of
    * the incremental snapshot no longer holds.
    *
    *  - [[ResumeSeed]] resumes into exactly the snapshot it was created for;
    *    if that snapshot was deleted, replaced or moved forward, its contracts
    *    would end up in the wrong snapshot.
    *  - [[SeedSnapshots]] and [[MarkAsSeeded]] assume no seed has started: with
    *    an incremental snapshot present, a seed is under way and must be
    *    resumed, not started again or marked as done.
    *
    * The check is not atomic with the task, so for seeding it only saves work:
    * `initializeIncrementalSnapshotForSeed` returns the snapshot a previous
    * attempt at the same seed created, and `insertSeedContracts` ignores
    * contracts already in the snapshot, so a seed started or resumed twice
    * stays correct.
    */
  override protected def isStaleTask(task: SeedTask)(implicit tc: TraceContext): Future[Boolean] =
    for {
      state <- seedProgress.seedState()
      current <- store.getIncrementalSnapshot(table)
    } yield state.exists(_.finishedSeeding) || (task match {
      case ResumeSeed(snapshot) => !current.contains(snapshot)
      case MarkAsSeeded | SeedSnapshots(_, _) => current.isDefined
    })
}

object AcsSnapshotSeedTrigger {

  val table: IncrementalAcsSnapshotTable = IncrementalAcsSnapshotTable.NextV2

  sealed trait SeedTask extends PrettyPrinting

  final case class ResumeSeed(snapshot: IncrementalAcsSnapshot) extends SeedTask {
    override def pretty: Pretty[this.type] = prettyOfClass(param("snapshot", _.snapshot))
  }

  case object MarkAsSeeded extends SeedTask {
    override def pretty: Pretty[this.type] = prettyOfObject[MarkAsSeeded.type]
  }

  final case class SeedSnapshots(at: CantonTimestamp, migrationId: Long) extends SeedTask {
    override def pretty: Pretty[this.type] = prettyOfClass(
      param("at", _.at),
      param("migrationId", _.migrationId),
    )
  }

  sealed trait Task
  object Task {
    case object Finished extends Task
    case object Wait extends Task
    final case class Run(task: SeedTask) extends Task
  }

  def retrieveTasks(
      migrationId: Long,
      snapshotsMayStart: Long => Future[Boolean],
      seedState: () => Future[AcsSnapshotSeed.State],
      getIncrementalSnapshot: () => Future[Option[IncrementalAcsSnapshot]],
      logger: TracedLogger,
  )(implicit tc: TraceContext, ec: ExecutionContext): Future[Task] =
    snapshotsMayStart(migrationId).flatMap {
      case true => Future.successful(Task.Finished)
      case false =>
        def resumeOrElse(otherwise: Task): Future[Task] =
          getIncrementalSnapshot().map {
            case Some(partiallySeeded) =>
              logger.info(
                s"Resuming the seed of the ACS snapshots into the incremental snapshot $partiallySeeded"
              )
              Task.Run(ResumeSeed(partiallySeeded))
            case None => otherwise
          }
        seedState().flatMap {
          case AcsSnapshotSeed.State.NotNeeded => Future.successful(Task.Finished)
          case AcsSnapshotSeed.State.Waiting(_) => resumeOrElse(Task.Wait)
          // History reaches back to genesis, so there's nothing to seed
          case AcsSnapshotSeed.State.Ready(AcsSnapshotSeed.Seed.FromGenesis) =>
            resumeOrElse(Task.Run(MarkAsSeeded))
          case AcsSnapshotSeed.State.Ready(AcsSnapshotSeed.Seed.At(at)) =>
            resumeOrElse(Task.Run(SeedSnapshots(at, migrationId)))
        }
    }
}
