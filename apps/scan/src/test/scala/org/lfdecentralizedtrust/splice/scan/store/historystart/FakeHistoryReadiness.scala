// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.store.historystart

import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.tracing.TraceContext

import scala.concurrent.Future

class FakeHistoryReadiness(
    backfilled: => Boolean = false,
    start: => Option[HistoryStart] = None,
    snapshotSeeded: Boolean = false,
    updateHistoryLoadComplete: Boolean = false,
    loadedFrom: Option[CantonTimestamp] = None,
    updateHistoryBeingLoaded: => Boolean = false,
) extends HistoryReadiness {
  override def isHistoryBackfilled(migrationId: Long)(implicit tc: TraceContext): Future[Boolean] =
    Future.successful(backfilled)

  override def historyStart()(implicit tc: TraceContext): Future[Option[HistoryStart]] =
    Future.successful(start)

  override def isAcsSnapshotSeeded(implicit tc: TraceContext): Future[Boolean] =
    Future.successful(snapshotSeeded)

  override private[scan] def isUpdateHistoryBeingLoaded(implicit
      tc: TraceContext
  ): Future[Boolean] =
    Future.successful(updateHistoryBeingLoaded)

  override protected[this] def isUpdateHistoryLoadComplete(implicit
      tc: TraceContext
  ): Future[Boolean] =
    Future.successful(updateHistoryLoadComplete)

  override protected[this] def updateHistoryLoadedFrom(implicit
      tc: TraceContext
  ): Future[Option[CantonTimestamp]] =
    Future.successful(loadedFrom)
}
