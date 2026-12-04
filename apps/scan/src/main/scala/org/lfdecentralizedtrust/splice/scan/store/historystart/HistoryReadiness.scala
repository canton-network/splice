// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.store.historystart

import com.digitalasset.canton.tracing.TraceContext
import org.lfdecentralizedtrust.splice.scan.store.ScanKeyValueProvider
import org.lfdecentralizedtrust.splice.scan.store.bulk.UpdateHistoryLoadFromBulkStorage
import org.lfdecentralizedtrust.splice.store.UpdateHistory

import scala.concurrent.{ExecutionContext, Future}

trait HistoryReadiness {
  def isHistoryBackfilled(migrationId: Long)(implicit tc: TraceContext): Future[Boolean]

  def historyStart()(implicit tc: TraceContext): Future[Option[HistoryStart]]

  def isAcsSnapshotSeeded(implicit tc: TraceContext): Future[Boolean]

  /** Whether [[org.lfdecentralizedtrust.splice.scan.store.bulk.UpdateHistoryLoadFromBulkStorage]]
    * recorded that it is complete, or does not run on this Scan.
    */
  def isUpdateHistoryLoadComplete(implicit tc: TraceContext): Future[Boolean]

  /** Whether this Scan holds the update history it can hold in its database:
    * from genesis, or, when its history starts later, from the start of the
    * analyzable time window once the update history before its history start
    * is loaded from bulk storage (if that load runs). Update history pruning
    * waits for it. False while the history start is not known.
    */
  final def isUpdateHistoryLoaded(implicit
      tc: TraceContext,
      ec: ExecutionContext,
  ): Future[Boolean] =
    historyStart().flatMap {
      case Some(HistoryStart.Genesis) => Future.successful(true)
      case Some(HistoryStart.From(_)) => isUpdateHistoryLoadComplete
      case None => Future.successful(false)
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

/** @param updateHistoryLoadRuns whether
  *   [[org.lfdecentralizedtrust.splice.scan.store.bulk.UpdateHistoryLoadFromBulkStorage]]
  *   runs on this Scan
  */
class ScanHistoryReadiness(
    updateHistory: UpdateHistory,
    scanHistoryStart: ScanHistoryStart,
    kvProvider: ScanKeyValueProvider,
    updateHistoryLoadRuns: Boolean,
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

  override def isUpdateHistoryLoadComplete(implicit tc: TraceContext): Future[Boolean] =
    if (updateHistoryLoadRuns) UpdateHistoryLoadFromBulkStorage.isComplete(kvProvider)
    else Future.successful(true)
}
