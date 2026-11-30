// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.store.historystart

import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.tracing.TraceContext
import org.lfdecentralizedtrust.splice.store.TimestampWithMigrationId
import org.lfdecentralizedtrust.splice.store.UpdateHistory.BackfillingState

import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.{ExecutionContext, Future}

trait UpdateHistoryListingSources {
  def backfillingState()(implicit tc: TraceContext): Future[BackfillingState]

  def historyStart()(implicit tc: TraceContext): Future[Option[HistoryStart]]

  def firstUpdateAfter(recordTime: CantonTimestamp)(implicit
      tc: TraceContext
  ): Future[Option[TimestampWithMigrationId]]
}

class UpdateHistoryListing(sources: UpdateHistoryListingSources)(implicit ec: ExecutionContext) {
  import UpdateHistoryListing.*

  private val firstOwnUpdate = new AtomicReference[Option[TimestampWithMigrationId]](None)

  def availability(after: Option[TimestampWithMigrationId])(implicit
      tc: TraceContext
  ): Future[Availability] =
    sources.backfillingState().flatMap {
      case BackfillingState.Complete => Future.successful(Available)
      case incomplete =>
        sources.historyStart().flatMap {
          case Some(HistoryStart.From(start)) => availabilityFrom(start, after)
          case Some(HistoryStart.Genesis) | None => Future.successful(Incomplete(incomplete))
        }
    }

  private def availabilityFrom(
      start: CantonTimestamp,
      after: Option[TimestampWithMigrationId],
  )(implicit tc: TraceContext): Future[Availability] =
    firstUpdateAfter(start).map {
      case None => NothingIngestedSince(start)
      case Some(first) if after.exists(isCoveredFrom(first)) => Available
      case Some(first) => AvailableFrom(first)
    }

  private def firstUpdateAfter(start: CantonTimestamp)(implicit
      tc: TraceContext
  ): Future[Option[TimestampWithMigrationId]] =
    firstOwnUpdate.get() match {
      case known @ Some(_) => Future.successful(known)
      case None =>
        sources.firstUpdateAfter(start).map { found =>
          found.foreach(first => firstOwnUpdate.set(Some(first)))
          found
        }
    }
}

object UpdateHistoryListing {
  sealed trait Availability extends Product with Serializable

  case object Available extends Availability

  final case class Incomplete(state: BackfillingState) extends Availability

  final case class NothingIngestedSince(start: CantonTimestamp) extends Availability

  final case class AvailableFrom(firstUpdate: TimestampWithMigrationId) extends Availability {
    def earliestAfter: TimestampWithMigrationId =
      firstUpdate.copy(timestamp = firstUpdate.timestamp.immediatePredecessor)
  }

  private def isCoveredFrom(first: TimestampWithMigrationId)(
      after: TimestampWithMigrationId
  ): Boolean =
    after.migrationId > first.migrationId ||
      (after.migrationId == first.migrationId &&
        after.timestamp >= first.timestamp.immediatePredecessor)
}
