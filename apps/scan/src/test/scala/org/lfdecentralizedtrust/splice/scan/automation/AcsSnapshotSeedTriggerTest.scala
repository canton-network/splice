// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.automation

import com.digitalasset.canton.BaseTest
import com.digitalasset.canton.data.CantonTimestamp
import org.lfdecentralizedtrust.splice.scan.config.ScanStorageConfig
import org.lfdecentralizedtrust.splice.scan.store.AcsSnapshotStore
import org.lfdecentralizedtrust.splice.scan.store.AcsSnapshotStore.IncrementalAcsSnapshot
import org.lfdecentralizedtrust.splice.scan.store.bulk.AcsSnapshotSeed
import org.scalatest.wordspec.AsyncWordSpec

import scala.concurrent.Future

class AcsSnapshotSeedTriggerTest extends AsyncWordSpec with BaseTest {

  private val migrationId = 4L

  private def cantonTimestamp(isoStr: String) =
    CantonTimestamp.assertFromInstant(java.time.Instant.parse(isoStr))

  private val seedTime = cantonTimestamp("2007-12-03T00:00:00.00Z")

  private val storageConfig = ScanStorageConfig(
    dbAcsSnapshotPeriodHours = 1,
    bulkAcsSnapshotPeriodHours = 1,
    bulkZstdBlockSize = 0L,
    bulkZstdFrameSize = 0L,
    bulkMaxFileSize = 0L,
    zstdCompressionLevel = 0,
  )

  private val partiallySeeded = IncrementalAcsSnapshot(
    snapshotId = 1L,
    historyId = 1L,
    tableName = AcsSnapshotStore.IncrementalAcsSnapshotTable.NextV2.tableName,
    recordTime = seedTime,
    migrationId = migrationId,
    targetRecordTime = seedTime,
  )

  private def tasks(
      mayStart: Boolean,
      state: AcsSnapshotSeed.State,
      incremental: Option[IncrementalAcsSnapshot],
  ) =
    AcsSnapshotSeedTrigger.retrieveTasks(
      migrationId,
      {
        case `migrationId` => Future.successful(mayStart)
        case other => fail(s"Unexpected migration $other")
      },
      () => Future.successful(state),
      () => Future.successful(incremental),
      logger,
    )

  "AcsSnapshotSeedTrigger" should {

    "finish once the snapshots may start" in {
      tasks(
        mayStart = true,
        AcsSnapshotSeed.State.Ready(AcsSnapshotSeed.Seed.At(seedTime)),
        Some(partiallySeeded),
      ).map(_ shouldBe AcsSnapshotSeedTrigger.Task.Finished)
    }

    "finish when no seed is needed, even with an incremental snapshot" in {
      tasks(mayStart = false, AcsSnapshotSeed.State.NotNeeded, Some(partiallySeeded))
        .map(_ shouldBe AcsSnapshotSeedTrigger.Task.Finished)
    }

    "do nothing while the seed is waiting" in {
      tasks(mayStart = false, AcsSnapshotSeed.State.Waiting("bulk storage"), None)
        .map(_ shouldBe AcsSnapshotSeedTrigger.Task.Run(None))
    }

    "seed the snapshots once the seed is ready" in {
      tasks(
        mayStart = false,
        AcsSnapshotSeed.State.Ready(AcsSnapshotSeed.Seed.At(seedTime)),
        None,
      ).map(
        _ shouldBe AcsSnapshotSeedTrigger.Task.Run(
          Some(AcsSnapshotSeedTrigger.SeedSnapshots(seedTime, migrationId))
        )
      )
    }

    "mark the snapshots as seeded when they start from genesis" in {
      tasks(mayStart = false, AcsSnapshotSeed.State.Ready(AcsSnapshotSeed.Seed.FromGenesis), None)
        .map(
          _ shouldBe AcsSnapshotSeedTrigger.Task.Run(Some(AcsSnapshotSeedTrigger.MarkAsSeeded))
        )
    }

    "resume a seed that did not complete" in {
      tasks(
        mayStart = false,
        AcsSnapshotSeed.State.Ready(AcsSnapshotSeed.Seed.At(seedTime.plusSeconds(3600L))),
        Some(partiallySeeded),
      ).map(
        _ shouldBe AcsSnapshotSeedTrigger.Task.Run(
          Some(AcsSnapshotSeedTrigger.ResumeSeed(partiallySeeded))
        )
      )
    }

    "resume a seed that did not complete while a new seed would wait" in {
      tasks(mayStart = false, AcsSnapshotSeed.State.Waiting("bulk storage"), Some(partiallySeeded))
        .map(
          _ shouldBe AcsSnapshotSeedTrigger.Task.Run(
            Some(AcsSnapshotSeedTrigger.ResumeSeed(partiallySeeded))
          )
        )
    }
  }

  "AcsSnapshotSeed.seedAt" should {
    val bulkConfig = storageConfig.copy(bulkAcsSnapshotPeriodHours = 4)
    val day = cantonTimestamp("2007-12-03T00:00:00.00Z")
    def hours(h: Long) = day.plus(java.time.Duration.ofHours(h))

    "on migration 0" should {
      "seed from the bulk snapshot at the start of the segment the window starts in" in {
        AcsSnapshotSeed.seedAt(
          bulkConfig,
          startOfWindow = hours(10),
          genesisSegmentEnd = None,
          migrationStart = AcsSnapshotSeed.MigrationStart.Genesis,
          firstOwnSegmentStart = CantonTimestamp.MaxValue,
        ) shouldBe AcsSnapshotSeed.Seed.At(hours(8))
      }

      "seed from the bulk snapshot the window starts at" in {
        AcsSnapshotSeed.seedAt(
          bulkConfig,
          startOfWindow = hours(12),
          genesisSegmentEnd = None,
          migrationStart = AcsSnapshotSeed.MigrationStart.Genesis,
          firstOwnSegmentStart = CantonTimestamp.MaxValue,
        ) shouldBe AcsSnapshotSeed.Seed.At(hours(12))
      }

      "seed from genesis with an unlimited window" in {
        AcsSnapshotSeed.seedAt(
          bulkConfig,
          startOfWindow = CantonTimestamp.MinValue,
          genesisSegmentEnd = Some(hours(4)),
          migrationStart = AcsSnapshotSeed.MigrationStart.Genesis,
          firstOwnSegmentStart = CantonTimestamp.MaxValue,
        ) shouldBe AcsSnapshotSeed.Seed.FromGenesis
      }

      "seed from genesis when the window starts in the genesis segment" in {
        AcsSnapshotSeed.seedAt(
          bulkConfig,
          startOfWindow = hours(2),
          genesisSegmentEnd = Some(hours(4)),
          migrationStart = AcsSnapshotSeed.MigrationStart.Genesis,
          firstOwnSegmentStart = CantonTimestamp.MaxValue,
        ) shouldBe AcsSnapshotSeed.Seed.FromGenesis
      }

      "seed from a bulk snapshot when the window starts after the genesis segment" in {
        AcsSnapshotSeed.seedAt(
          bulkConfig,
          startOfWindow = hours(6),
          genesisSegmentEnd = Some(hours(4)),
          migrationStart = AcsSnapshotSeed.MigrationStart.Genesis,
          firstOwnSegmentStart = CantonTimestamp.MaxValue,
        ) shouldBe AcsSnapshotSeed.Seed.At(hours(4))
      }

      "seed from the first own segment start when the window starts after it" in {
        AcsSnapshotSeed.seedAt(
          bulkConfig,
          startOfWindow = hours(10),
          genesisSegmentEnd = Some(hours(4)),
          migrationStart = AcsSnapshotSeed.MigrationStart.Genesis,
          firstOwnSegmentStart = hours(4),
        ) shouldBe AcsSnapshotSeed.Seed.At(hours(4))
      }
    }

    "on a migration above 0" should {
      "seed from the first bulk snapshot of the current migration with an unlimited window" in {
        AcsSnapshotSeed.seedAt(
          bulkConfig,
          startOfWindow = CantonTimestamp.MinValue,
          genesisSegmentEnd = Some(hours(4)),
          migrationStart = AcsSnapshotSeed.MigrationStart.AfterEarlierMigrations(hours(5)),
          firstOwnSegmentStart = CantonTimestamp.MaxValue,
        ) shouldBe AcsSnapshotSeed.Seed.At(hours(8))
      }

      "seed from the first bulk snapshot of the current migration when the window starts in an earlier migration" in {
        AcsSnapshotSeed.seedAt(
          bulkConfig,
          startOfWindow = hours(6),
          genesisSegmentEnd = Some(hours(4)),
          migrationStart = AcsSnapshotSeed.MigrationStart.AfterEarlierMigrations(hours(5)),
          firstOwnSegmentStart = CantonTimestamp.MaxValue,
        ) shouldBe AcsSnapshotSeed.Seed.At(hours(8))
      }

      "seed at the next bulk snapshot when the first update of the migration is exactly at a bulk snapshot time" in {
        AcsSnapshotSeed.seedAt(
          bulkConfig,
          startOfWindow = CantonTimestamp.MinValue,
          genesisSegmentEnd = Some(hours(4)),
          migrationStart = AcsSnapshotSeed.MigrationStart.AfterEarlierMigrations(hours(4)),
          firstOwnSegmentStart = CantonTimestamp.MaxValue,
        ) shouldBe AcsSnapshotSeed.Seed.At(hours(8))
      }

      "seed at the last bulk snapshot at or before the window start when that is after the first bulk snapshot of the migration" in {
        AcsSnapshotSeed.seedAt(
          bulkConfig,
          startOfWindow = hours(13),
          genesisSegmentEnd = Some(hours(4)),
          migrationStart = AcsSnapshotSeed.MigrationStart.AfterEarlierMigrations(hours(1)),
          firstOwnSegmentStart = CantonTimestamp.MaxValue,
        ) shouldBe AcsSnapshotSeed.Seed.At(hours(12))
      }

      "seed from the first own segment start when the window starts after it" in {
        AcsSnapshotSeed.seedAt(
          bulkConfig,
          startOfWindow = hours(20),
          genesisSegmentEnd = Some(hours(4)),
          migrationStart = AcsSnapshotSeed.MigrationStart.AfterEarlierMigrations(hours(1)),
          firstOwnSegmentStart = hours(8),
        ) shouldBe AcsSnapshotSeed.Seed.At(hours(8))
      }
    }
  }
}
