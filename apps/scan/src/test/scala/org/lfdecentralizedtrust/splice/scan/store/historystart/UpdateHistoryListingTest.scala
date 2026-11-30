// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.store.historystart

import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.{BaseTest, HasExecutionContext}
import org.lfdecentralizedtrust.splice.data.CantonTimestampExtensions.*
import org.lfdecentralizedtrust.splice.scan.store.historystart.UpdateHistoryListing.*
import org.lfdecentralizedtrust.splice.store.TimestampWithMigrationId
import org.lfdecentralizedtrust.splice.store.UpdateHistory.BackfillingState
import org.scalatest.wordspec.AsyncWordSpec

import java.time.Instant

class UpdateHistoryListingTest extends AsyncWordSpec with BaseTest with HasExecutionContext {

  private val migrationId = 3L
  private val start = CantonTimestamp.tryFromInstant(Instant.parse("2026-01-02T10:15:00Z"))
  private val first = TimestampWithMigrationId(start.plusSeconds(5), migrationId)
  private val incomplete = BackfillingState.InProgress(
    updatesComplete = false,
    importUpdatesComplete = false,
  )

  private def joining(firstUpdate: Option[TimestampWithMigrationId] = Some(first)) =
    new FakeUpdateHistoryListingSources(
      state = BackfillingState.NotInitialized,
      start = Some(HistoryStart.From(start)),
      firstUpdate = firstUpdate,
    )

  private def after(timestamp: CantonTimestamp, migration: Long = migrationId) =
    Some(TimestampWithMigrationId(timestamp, migration))

  "availability" should {
    "serve every request once backfilling is complete, without asking for the history start" in {
      new UpdateHistoryListing(
        new FakeUpdateHistoryListingSources(start = fail("not asked"))
      ).availability(None).map(_ shouldBe Available)
    }

    "report the backfilling state while the history starts at genesis" in {
      new UpdateHistoryListing(
        new FakeUpdateHistoryListingSources(state = incomplete, start = Some(HistoryStart.Genesis))
      ).availability(after(first.timestamp)).map(_ shouldBe Incomplete(incomplete))
    }

    "report the backfilling state while the history start is not determined" in {
      new UpdateHistoryListing(
        new FakeUpdateHistoryListingSources(state = BackfillingState.NotInitialized)
      ).availability(after(first.timestamp))
        .map(_ shouldBe Incomplete(BackfillingState.NotInitialized))
    }

    "ask to wait while nothing is ingested since the history start" in {
      new UpdateHistoryListing(joining(firstUpdate = None))
        .availability(after(first.timestamp))
        .map(_ shouldBe NothingIngestedSince(start))
    }

    "serve a joining Scan from its first update after the history start" in {
      val listing = new UpdateHistoryListing(joining())
      for {
        justBefore <- listing.availability(after(first.timestamp.immediatePredecessor))
        atFirst <- listing.availability(after(first.timestamp))
        later <- listing.availability(after(first.timestamp.plusSeconds(60)))
        laterMigration <- listing.availability(after(start.plusSeconds(-60), migrationId + 1))
      } yield {
        justBefore shouldBe Available
        atFirst shouldBe Available
        later shouldBe Available
        laterMigration shouldBe Available
      }
    }

    "not serve a joining Scan before its first update after the history start" in {
      val listing = new UpdateHistoryListing(joining())
      for {
        noCursor <- listing.availability(None)
        beforeFirst <- listing.availability(after(first.timestamp.plusSeconds(-1)))
        earlierMigration <- listing.availability(after(first.timestamp, migrationId - 1))
      } yield {
        noCursor shouldBe AvailableFrom(first)
        beforeFirst shouldBe AvailableFrom(first)
        earlierMigration shouldBe AvailableFrom(first)
        AvailableFrom(first).earliestAfter shouldBe TimestampWithMigrationId(
          first.timestamp.immediatePredecessor,
          migrationId,
        )
      }
    }

    "look up the first update after the history start only until it is found" in {
      val sources = joining()
      val listing = new UpdateHistoryListing(sources)
      for {
        _ <- listing.availability(None)
        _ <- listing.availability(after(first.timestamp))
      } yield sources.firstUpdateLookups.get() shouldBe 1
    }
  }
}
