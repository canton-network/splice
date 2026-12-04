// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.store.historystart

import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.{BaseTest, HasExecutionContext}
import org.lfdecentralizedtrust.splice.data.CantonTimestampExtensions.*
import org.scalatest.wordspec.AsyncWordSpec

import java.time.Instant

class HistoryReadinessTest extends AsyncWordSpec with BaseTest with HasExecutionContext {

  private val migrationId = 3L
  private val from =
    HistoryStart.From(CantonTimestamp.tryFromInstant(Instant.parse("2026-01-02T10:15:00Z")))

  "acsSnapshotsMayStart" should {
    "allow snapshots once the history is backfilled, without asking for the history start" in {
      new FakeHistoryReadiness(backfilled = true, start = fail("not asked"))
        .acsSnapshotsMayStart(migrationId)
        .map(_ shouldBe true)
    }

    "wait while the history start is not determined" in {
      new FakeHistoryReadiness(start = None, snapshotSeeded = true)
        .acsSnapshotsMayStart(migrationId)
        .map(_ shouldBe false)
    }

    "wait for the backfill when the history starts at genesis" in {
      new FakeHistoryReadiness(start = Some(HistoryStart.Genesis), snapshotSeeded = true)
        .acsSnapshotsMayStart(migrationId)
        .map(_ shouldBe false)
    }

    "wait for the snapshot seed when the history starts after genesis" in {
      new FakeHistoryReadiness(start = Some(from), snapshotSeeded = false)
        .acsSnapshotsMayStart(migrationId)
        .map(_ shouldBe false)
    }

    "allow snapshots once the snapshot seed is loaded when the history starts after genesis" in {
      new FakeHistoryReadiness(start = Some(from), snapshotSeeded = true)
        .acsSnapshotsMayStart(migrationId)
        .map(_ shouldBe true)
    }
  }

  "isUpdateHistoryLoaded" should {
    "be false while the history start is not determined" in {
      new FakeHistoryReadiness(
        start = None,
        updateHistoryLoadComplete = true,
      ).isUpdateHistoryLoaded.futureValue shouldBe false
    }

    "be true when the history starts at genesis, without a load" in {
      new FakeHistoryReadiness(
        start = Some(HistoryStart.Genesis),
        updateHistoryLoadComplete = false,
      ).isUpdateHistoryLoaded.futureValue shouldBe true
    }

    "wait for the load when the history starts after genesis" in {
      new FakeHistoryReadiness(
        start = Some(from),
        updateHistoryLoadComplete = false,
      ).isUpdateHistoryLoaded.futureValue shouldBe false
    }

    "be true once the load is complete when the history starts after genesis" in {
      new FakeHistoryReadiness(
        start = Some(from),
        updateHistoryLoadComplete = true,
      ).isUpdateHistoryLoaded.futureValue shouldBe true
    }
  }

  "isUpdateHistoryLoadedFrom" should {
    "be true when the history starts at genesis" in {
      new FakeHistoryReadiness(start = Some(HistoryStart.Genesis))
        .isUpdateHistoryLoadedFrom(CantonTimestamp.Epoch)
        .futureValue shouldBe true
    }

    "be false while the update history is loaded" in {
      new FakeHistoryReadiness(
        start = Some(from),
        updateHistoryLoadComplete = false,
        loadedFrom = Some(CantonTimestamp.Epoch),
      ).isUpdateHistoryLoadedFrom(CantonTimestamp.Epoch).futureValue shouldBe false
    }

    "be true once loaded without gaps from that time on" in {
      new FakeHistoryReadiness(
        start = Some(from),
        updateHistoryLoadComplete = true,
        loadedFrom = Some(CantonTimestamp.Epoch),
      ).isUpdateHistoryLoadedFrom(CantonTimestamp.Epoch.plusSeconds(1)).futureValue shouldBe true
    }

    "be false once loaded with a gap after that time" in {
      new FakeHistoryReadiness(
        start = Some(from),
        updateHistoryLoadComplete = true,
        loadedFrom = Some(CantonTimestamp.Epoch.plusSeconds(2)),
      ).isUpdateHistoryLoadedFrom(CantonTimestamp.Epoch.plusSeconds(1)).futureValue shouldBe false
    }
  }
}
