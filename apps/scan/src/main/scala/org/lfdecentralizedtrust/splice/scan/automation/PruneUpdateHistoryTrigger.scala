// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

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
import org.lfdecentralizedtrust.splice.scan.automation.PruneUpdateHistoryTrigger.PrunableDay
import org.lfdecentralizedtrust.splice.scan.metrics.UpdateHistoryPruningMetrics
import org.lfdecentralizedtrust.splice.scan.store.bulk.{BulkObjectKind, BulkStorageReader}
import org.lfdecentralizedtrust.splice.scan.store.historystart.HistoryReadiness
import org.lfdecentralizedtrust.splice.store.UpdateHistory

import java.time.{LocalDate, ZoneOffset}
import scala.concurrent.{ExecutionContextExecutor, Future}

class PruneUpdateHistoryTrigger(
    updateHistory: UpdateHistory,
    bulkStorage: BulkStorageReader,
    historyReadiness: HistoryReadiness,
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
      for {
        legacy <- updateHistory.legacyTablesExist()
        loaded <- historyReadiness.isUpdateHistoryLoaded
        committed <- bulkStorage.getCommittedProgressTimestamp(Some(BulkObjectKind.Updates))
        days <- updateHistory.listDatesWithAnyPartition()
      } yield {
        if (!loaded)
          logger.debug(
            "Not pruning update history while it is being loaded from bulk storage, or its history start is not known"
          )
        PruneUpdateHistoryTrigger
          .prunable(
            days,
            updateHistory.startAnalyzableTimeWindow,
            committed,
            updateHistoryLoaded = loaded,
            legacyTablesExist = legacy,
          )
          .map(PrunableDay(_))
          .toList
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

  def startOf(day: LocalDate): CantonTimestamp =
    CantonTimestamp.assertFromInstant(day.atStartOfDay(ZoneOffset.UTC).toInstant)

  /** The oldest day whose partitions can be dropped: it ends before the start
    * of the analyzable time window and is committed to bulk storage. Nothing
    * while legacy tables exist, nor until the update history is loaded
    * ([[HistoryReadiness.isUpdateHistoryLoaded]]): the load creates partitions
    * for the days it loads, and inserts into them.
    */
  private[automation] def prunable(
      days: Set[LocalDate],
      startAtw: Option[CantonTimestamp],
      committedInBulkStorage: CantonTimestamp,
      updateHistoryLoaded: Boolean,
      legacyTablesExist: Boolean,
  ): Option[LocalDate] =
    for {
      atw <- startAtw
      if updateHistoryLoaded && !legacyTablesExist
      upTo = atw min committedInBulkStorage
      day <- days.filter(day => startOf(day.plusDays(1)) <= upTo).minOption
    } yield day
}
