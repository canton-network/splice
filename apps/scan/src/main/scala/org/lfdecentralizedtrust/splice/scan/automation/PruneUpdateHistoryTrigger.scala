// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.scan.automation

import com.daml.metrics.api.MetricsContext
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.lifecycle.{AsyncOrSyncCloseable, SyncCloseable}
import com.digitalasset.canton.logging.pretty.{Pretty, PrettyPrinting}
import com.digitalasset.canton.tracing.TraceContext
import io.opentelemetry.api.trace.Tracer
import org.apache.pekko.stream.Materializer
import org.lfdecentralizedtrust.splice.automation.{
  PollingParallelTaskExecutionTrigger,
  TaskOutcome,
  TaskSuccess,
  TriggerContext,
}
import org.lfdecentralizedtrust.splice.scan.automation.PruneUpdateHistoryTrigger.{
  CannotPruneReason,
  PrunableDay,
}
import org.lfdecentralizedtrust.splice.scan.metrics.UpdateHistoryPruningMetrics
import org.lfdecentralizedtrust.splice.scan.store.AcsSnapshotStore
import org.lfdecentralizedtrust.splice.scan.store.bulk.{BulkObjectKind, BulkStorageReader}
import org.lfdecentralizedtrust.splice.scan.store.dsorulesbackfilling.DsoRulesBackfillingStore
import org.lfdecentralizedtrust.splice.scan.store.historystart.HistoryReadiness
import org.lfdecentralizedtrust.splice.scan.store.votesbackfilling.VotesBackfillingStore
import org.lfdecentralizedtrust.splice.store.UpdateHistory

import java.time.{LocalDate, ZoneOffset}
import scala.concurrent.{ExecutionContextExecutor, Future}

class PruneUpdateHistoryTrigger(
    updateHistory: UpdateHistory,
    bulkStorage: BulkStorageReader,
    historyReadiness: HistoryReadiness,
    acsSnapshotStore: AcsSnapshotStore,
    dsoRulesStore: DsoRulesBackfillingStore,
    votesStore: VotesBackfillingStore,
    protected val context: TriggerContext,
)(implicit
    ec: ExecutionContextExecutor,
    override val tracer: Tracer,
    mat: Materializer,
) extends PollingParallelTaskExecutionTrigger[PrunableDay] {

  private val pruningMetrics = new UpdateHistoryPruningMetrics(context.metricsFactory)(
    MetricsContext("current_migration_id" -> updateHistory.domainMigrationId.toString)
  )

  override protected def retrieveTasks()(implicit
      tc: TraceContext
  ): Future[Seq[PrunableDay]] =
    if (!updateHistory.isReady) Future.successful(Seq.empty)
    else
      updateHistory.legacyTablesExist().flatMap {
        case true => Future.successful(Seq.empty)
        case false =>
          historyReadiness.isUpdateHistoryBeingLoaded.flatMap {
            case true =>
              logger.debug("Not pruning update history while it is being loaded from bulk storage")
              Future.successful(Seq.empty)
            case false =>
              incompleteBackfillings().flatMap {
                case incomplete if incomplete.nonEmpty =>
                  logger.info(
                    s"Not pruning the update history yet: backfilling the ${incomplete.mkString(" and ")} store is not complete, and it may need the update history"
                  )
                  Future.successful(Seq.empty)
                case _ => prunableDays()
              }
          }
      }

  /** Names of the stores whose backfilling is not complete.
    * Their backfilling copies from the local update history first, so pruning it before they are
    * complete would lose that data for good.
    */
  private def incompleteBackfillings()(implicit tc: TraceContext): Future[Seq[String]] =
    for {
      dsoRulesComplete <- dsoRulesStore.isBackfillingComplete()
      votesComplete <- votesStore.isBackfillingComplete()
    } yield Seq("DsoRules" -> dsoRulesComplete, "votes" -> votesComplete).collect {
      case (name, false) => name
    }

  private def prunableDays()(implicit tc: TraceContext): Future[Seq[PrunableDay]] =
    for {
      committed <- bulkStorage.getCommittedProgressTimestamp(
        Some(BulkObjectKind.Updates)
      )
      latestSnapshot <- acsSnapshotStore.lookupSnapshotAtOrBefore(
        updateHistory.domainMigrationId,
        CantonTimestamp.MaxValue,
      )
      days <- updateHistory.listDatesWithAnyPartition()
    } yield PruneUpdateHistoryTrigger.prunable(
      days,
      updateHistory.startAnalyzableTimeWindow,
      committed,
      latestSnapshot.map(_.snapshotRecordTime),
    ) match {
      case Right(day) => Seq(PrunableDay(day))
      case Left(CannotPruneReason.NeededByAcsSnapshots(day, None)) =>
        logger.info(
          s"Not pruning the update history of $day yet: the ACS snapshots need its updates, and there is no ACS snapshot yet"
        )
        Seq.empty
      case Left(CannotPruneReason.NeededByAcsSnapshots(day, Some(latestSnapshot))) =>
        logger.info(
          s"Not pruning the update history of $day yet: the ACS snapshots need its updates, and the latest ACS snapshot is at $latestSnapshot"
        )
        Seq.empty
      case Left(
            reason @ (CannotPruneReason.UnlimitedAnalyzableTimeWindow |
            CannotPruneReason.NoDayBeforeWindowAndCommitted)
          ) =>
        logger.debug(s"Not pruning the update history: $reason")
        Seq.empty
    }

  override protected def completeTask(task: PrunableDay)(implicit
      tc: TraceContext
  ): Future[TaskOutcome] =
    updateHistory.dropPartitions(task.day).map { _ =>
      pruningMetrics.recordDropped(PruneUpdateHistoryTrigger.startOf(task.day.plusDays(1)))
      TaskSuccess(s"Dropped the update history partitions of ${task.day}")
    }

  override protected def isStaleTask(task: PrunableDay)(implicit
      tc: TraceContext
  ): Future[Boolean] = Future.successful(false)

  override def closeAsync(): Seq[AsyncOrSyncCloseable] =
    super.closeAsync() :+
      SyncCloseable("UpdateHistoryPruningMetrics", pruningMetrics.close())
}

object PruneUpdateHistoryTrigger {

  final case class PrunableDay(day: LocalDate) extends PrettyPrinting {
    override def pretty: Pretty[PrunableDay] = prettyOfClass(param("day", _.day.toString.unquoted))
  }

  sealed trait CannotPruneReason extends Product with Serializable
  object CannotPruneReason {
    case object UnlimitedAnalyzableTimeWindow extends CannotPruneReason
    case object NoDayBeforeWindowAndCommitted extends CannotPruneReason
    final case class NeededByAcsSnapshots(day: LocalDate, latestSnapshot: Option[CantonTimestamp])
        extends CannotPruneReason
  }

  def startOf(day: LocalDate): CantonTimestamp =
    CantonTimestamp.assertFromInstant(day.atStartOfDay(ZoneOffset.UTC).toInstant)

  /** The oldest day whose partitions can be dropped: it ends before the start
    * of the analyzable time window, is committed to bulk storage, and the ACS
    * snapshots no longer need its updates. Only asked once no legacy tables
    * exist and the update history is not being loaded
    * ([[HistoryReadiness.isUpdateHistoryBeingLoaded]]): the load creates
    * partitions for the days it loads, and inserts into them.
    */
  private[automation] def prunable(
      days: Set[LocalDate],
      startAtw: Option[CantonTimestamp],
      committedInBulkStorage: CantonTimestamp,
      acsSnapshotsUpTo: Option[CantonTimestamp],
  ): Either[CannotPruneReason, LocalDate] = {
    def end(day: LocalDate) = startOf(day.plusDays(1))
    for {
      atw <- startAtw.toRight(CannotPruneReason.UnlimitedAnalyzableTimeWindow)
      day <- days
        .filter(day => end(day) <= (atw min committedInBulkStorage))
        .minOption
        .toRight(CannotPruneReason.NoDayBeforeWindowAndCommitted)
      _ <- Either.cond(
        acsSnapshotsUpTo.exists(end(day) <= _),
        (),
        CannotPruneReason.NeededByAcsSnapshots(day, acsSnapshotsUpTo),
      )
    } yield day
  }
}
