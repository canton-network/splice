// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.store.historystart

import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.tracing.TraceContext
import org.lfdecentralizedtrust.splice.store.{
  HardLimit,
  TimestampWithMigrationId,
  UpdateHistory,
}
import org.lfdecentralizedtrust.splice.store.UpdateHistory.BackfillingState

import scala.concurrent.{ExecutionContext, Future}

class ScanUpdateHistoryListingSources(
    updateHistory: UpdateHistory,
    scanHistoryStart: ScanHistoryStart,
)(implicit ec: ExecutionContext)
    extends UpdateHistoryListingSources {

  override def backfillingState()(implicit tc: TraceContext): Future[BackfillingState] =
    updateHistory.getBackfillingState()

  override def historyStart()(implicit tc: TraceContext): Future[Option[HistoryStart]] =
    scanHistoryStart.get

  override def firstUpdateAfter(recordTime: CantonTimestamp)(implicit
      tc: TraceContext
  ): Future[Option[TimestampWithMigrationId]] =
    updateHistory
      .getUpdatesWithoutImportUpdates(
        Some(TimestampWithMigrationId(recordTime, updateHistory.domainMigrationId)),
        HardLimit.tryCreate(1),
      )
      .map(_.headOption.map { first =>
        TimestampWithMigrationId(first.update.update.recordTime, first.migrationId)
      })
}
