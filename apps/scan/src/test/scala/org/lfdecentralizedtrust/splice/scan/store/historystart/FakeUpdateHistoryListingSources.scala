// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.store.historystart

import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.tracing.TraceContext
import org.lfdecentralizedtrust.splice.store.TimestampWithMigrationId
import org.lfdecentralizedtrust.splice.store.UpdateHistory.BackfillingState

import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.Future

class FakeUpdateHistoryListingSources(
    state: => BackfillingState = BackfillingState.Complete,
    start: => Option[HistoryStart] = None,
    firstUpdate: => Option[TimestampWithMigrationId] = None,
) extends UpdateHistoryListingSources {
  val firstUpdateLookups = new AtomicInteger(0)

  override def backfillingState()(implicit tc: TraceContext): Future[BackfillingState] =
    Future.successful(state)

  override def historyStart()(implicit tc: TraceContext): Future[Option[HistoryStart]] =
    Future.successful(start)

  override def firstUpdateAfter(recordTime: CantonTimestamp)(implicit
      tc: TraceContext
  ): Future[Option[TimestampWithMigrationId]] = {
    firstUpdateLookups.incrementAndGet()
    Future.successful(firstUpdate)
  }
}
