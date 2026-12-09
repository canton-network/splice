// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.store.historystart

import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.tracing.TraceContext
import org.lfdecentralizedtrust.splice.scan.store.bulk.UpdateHistoryLoadFromBulkStorage
import org.lfdecentralizedtrust.splice.store.UpdateHistory

import scala.concurrent.{ExecutionContext, Future}

trait HistoryReadiness {
  def isHistoryBackfilled(migrationId: Long)(implicit tc: TraceContext): Future[Boolean]

  def historyStart()(implicit tc: TraceContext): Future[Option[HistoryStart]]

  def isAcsSnapshotSeeded(implicit tc: TraceContext): Future[Boolean]

  /** Whether [[UpdateHistoryLoadFromBulkStorage]] recorded that it is
    * complete, or does not run on this Scan and never started.
    */
  protected[this] def isUpdateHistoryLoadComplete(implicit tc: TraceContext): Future[Boolean]

  /** From when the update history that [[UpdateHistoryLoadFromBulkStorage]]
    * loaded has no gaps, if it loaded anything.
    */
  protected[this] def updateHistoryLoadedFrom(implicit
      tc: TraceContext
  ): Future[Option[CantonTimestamp]]

  /** Whether [[UpdateHistoryLoadFromBulkStorage]] runs on this Scan and is
    * not complete, so it may still insert into the partitions of the days it
    * loads. Update history pruning waits while it is.
    */
  private[scan] def isUpdateHistoryBeingLoaded(implicit tc: TraceContext): Future[Boolean]

  /** Whether this Scan holds the update history it can hold in its database:
    * from genesis, or, when its history starts later, from the start of the
    * analyzable time window once the update history before its history start
    * is loaded from bulk storage (if that load runs). False while the history
    * start is not known.
    */
  private[scan] final def isUpdateHistoryLoaded(implicit
      tc: TraceContext,
      ec: ExecutionContext,
  ): Future[Boolean] =
    historyStart().flatMap {
      case Some(HistoryStart.Genesis) => Future.successful(true)
      case Some(HistoryStart.From(_)) => isUpdateHistoryLoadComplete
      case None => Future.successful(false)
    }

  /** Whether this Scan's update history holds every update from `from` on,
    * as far as the update history load is concerned: it is loaded
    * ([[isUpdateHistoryLoaded]]), and the load skipped no segment after
    * `from`. The votes store reads its own update history only then.
    */
  private[scan] final def isUpdateHistoryLoadedFrom(from: CantonTimestamp)(implicit
      tc: TraceContext,
      ec: ExecutionContext,
  ): Future[Boolean] =
    isUpdateHistoryLoaded.flatMap {
      case false => Future.successful(false)
      case true => updateHistoryLoadedFrom.map(_.forall(_ <= from))
    }

  final def acsSnapshotsMayStart(migrationId: Long)(implicit
      tc: TraceContext,
      ec: ExecutionContext,
  ): Future[Boolean] =
    isHistoryBackfilled(migrationId).flatMap { backfilled =>
      if (backfilled) Future.successful(true)
      else
        historyStart().flatMap {
          case Some(HistoryStart.From(_)) => isAcsSnapshotSeeded
          case Some(HistoryStart.Genesis) | None => Future.successful(false)
        }
    }
}

class ScanHistoryReadiness(
    updateHistory: UpdateHistory,
    scanHistoryStart: ScanHistoryStart,
    updateHistoryLoadProgress: UpdateHistoryLoadFromBulkStorage.ProgressReader,
)(implicit ec: ExecutionContext)
    extends HistoryReadiness {

  override def isHistoryBackfilled(migrationId: Long)(implicit
      tc: TraceContext
  ): Future[Boolean] =
    if (updateHistory.isReady) updateHistory.isHistoryBackfilled(migrationId)
    else Future.successful(false)

  override def historyStart()(implicit tc: TraceContext): Future[Option[HistoryStart]] =
    scanHistoryStart.get

  override def isAcsSnapshotSeeded(implicit tc: TraceContext): Future[Boolean] =
    Future.successful(false)

  override private[scan] def isUpdateHistoryBeingLoaded(implicit
      tc: TraceContext
  ): Future[Boolean] =
    updateHistoryLoadProgress.isLoading()

  override protected[this] def isUpdateHistoryLoadComplete(implicit
      tc: TraceContext
  ): Future[Boolean] =
    updateHistoryLoadProgress.isLoadComplete()

  override protected[this] def updateHistoryLoadedFrom(implicit
      tc: TraceContext
  ): Future[Option[CantonTimestamp]] =
    updateHistoryLoadProgress.readLoadedFrom()
}
