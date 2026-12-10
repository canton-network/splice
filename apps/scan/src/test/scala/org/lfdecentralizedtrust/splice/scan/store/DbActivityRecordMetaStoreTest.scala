// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.store

import com.digitalasset.canton.HasExecutionContext
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.lifecycle.FutureUnlessShutdown
import com.digitalasset.canton.resource.DbStorage
import com.digitalasset.canton.tracing.TraceContext
import com.daml.metrics.api.noop.NoOpMetricsFactory
import org.lfdecentralizedtrust.splice.scan.config.AnalyzableTimeWindowConfig
import org.lfdecentralizedtrust.splice.scan.store.ActivityRecordMetaStore.RoundIngestionStatus
import org.lfdecentralizedtrust.splice.scan.store.db.DbActivityRecordMetaStore
import org.lfdecentralizedtrust.splice.store.{HistoryMetrics, StoreTestBase, UpdateHistory}
import org.lfdecentralizedtrust.splice.store.UpdateHistory.BackfillingRequirement
import org.lfdecentralizedtrust.splice.store.db.{AcsJdbcTypes, SplicePostgresTest}
import org.lfdecentralizedtrust.splice.util.FutureUnlessShutdownUtil.futureUnlessShutdownToFuture

import java.util.concurrent.atomic.AtomicLong
import scala.concurrent.Future

class DbActivityRecordMetaStoreTest
    extends StoreTestBase
    with HasExecutionContext
    with SplicePostgresTest {

  private val migrationId = 0L

  "DbActivityRecordMetaStore" should {

    // ============ Combine semantics ============

    "return None for all round-completion queries when neither side has a meta row" in {
      for {
        metaStore <- newStores()
        startedAt <- metaStore.startedIngestingAt
        earliestComplete <- metaStore.earliestRoundWithCompleteAppActivity()
        latestComplete <- metaStore.latestRoundWithCompleteAppActivity()
      } yield {
        startedAt shouldBe None
        earliestComplete shouldBe None
        latestComplete shouldBe None
      }
    }

    "return None for earliestRoundWithCompleteAppActivity when the merged last_archived is below the merged earliest_complete" in {
      for {
        metaStore <- newStores()
        // Worked example: merged earliest_ingested = max(4,6) = 6, merged
        // last_archived = min(5,7) = 5. Earliest complete would be 7, but
        // 5 < 7, so there is no complete merged round yet.
        _ <- metaStore.insertAppActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(100L),
          4L,
          Some(5L),
        )
        _ <- metaStore.insertExtraActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(200L),
          6L,
          Some(7L),
        )
        combined <- metaStore.earliestRoundWithCompleteAppActivity()
      } yield {
        combined shouldBe None
      }
    }

    "return None for earliestRoundWithCompleteAppActivity on the per-side-then-combine divergence case" in {
      for {
        metaStore <- newStores()
        // Pin the invariant: per-side earliest_complete values are 4 (app,
        // via 3+1 with la=4) and 5 (extra, via 4+1 with la=5). A buggy
        // per-side-then-max combine would return Some(5), but round 5 is
        // not complete on the app side (its last_archived is 4). The
        // correct merged answer is None: merged earliest_ingested = 4,
        // merged last_archived = 4, 4 < 4+1.
        _ <- metaStore.insertAppActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(100L),
          3L,
          Some(4L),
        )
        _ <- metaStore.insertExtraActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(200L),
          4L,
          Some(5L),
        )
        combined <- metaStore.earliestRoundWithCompleteAppActivity()
      } yield {
        combined shouldBe None
      }
    }

    "return the merged earliest complete when both sides have archived past it" in {
      for {
        metaStore <- newStores()
        // Merged earliest_ingested = max(3,4) = 4; merged last_archived =
        // min(10,12) = 10; earliest_complete = 5 and 10 >= 5.
        _ <- metaStore.insertAppActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(100L),
          3L,
          Some(10L),
        )
        _ <- metaStore.insertExtraActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(200L),
          4L,
          Some(12L),
        )
        combined <- metaStore.earliestRoundWithCompleteAppActivity()
      } yield {
        combined shouldBe Some(5L)
      }
    }

    "return the boundary round for earliestRoundWithCompleteAppActivity when merged last_archived equals merged earliest_complete" in {
      for {
        metaStore <- newStores()
        // Merged earliest_ingested = max(4,4) = 4; merged last_archived =
        // min(5,5) = 5; earliest_complete = 5 and 5 >= 5.
        _ <- metaStore.insertAppActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(100L),
          4L,
          Some(5L),
        )
        _ <- metaStore.insertExtraActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(200L),
          4L,
          Some(5L),
        )
        combined <- metaStore.earliestRoundWithCompleteAppActivity()
      } yield {
        combined shouldBe Some(5L)
      }
    }

    "pass the app-side earliestRoundWithCompleteAppActivity through when the extra side is absent (TODO(#249))" in {
      for {
        metaStore <- newStores()
        _ <- metaStore.insertAppActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(100L),
          4L,
          Some(5L),
        )
        combined <- metaStore.earliestRoundWithCompleteAppActivity()
      } yield {
        // App-only semantics under the TODO(#249) guard — earliest
        // complete uses the app-side values.
        combined shouldBe Some(5L)
      }
    }

    "return the merged last_archived for latestRoundWithCompleteAppActivity" in {
      for {
        metaStore <- newStores()
        // Merged earliest_ingested = max(4,4) = 4; merged last_archived =
        // min(10,8) = 8; 8 >= 5 so the latest complete round is 8.
        _ <- metaStore.insertAppActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(100L),
          4L,
          Some(10L),
        )
        _ <- metaStore.insertExtraActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(200L),
          4L,
          Some(8L),
        )
        combined <- metaStore.latestRoundWithCompleteAppActivity()
      } yield {
        combined shouldBe Some(8L)
      }
    }

    "return None for latestRoundWithCompleteAppActivity when the merged range is empty" in {
      for {
        metaStore <- newStores()
        // Same inputs as the earlier worked example: merged last_archived = 5
        // is below merged earliest_complete = 7, so no complete merged round.
        _ <- metaStore.insertAppActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(100L),
          4L,
          Some(5L),
        )
        _ <- metaStore.insertExtraActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(200L),
          6L,
          Some(7L),
        )
        combined <- metaStore.latestRoundWithCompleteAppActivity()
      } yield {
        combined shouldBe None
      }
    }

    "pass the app-side latestRoundWithCompleteAppActivity through even when the extra side is partial (TODO(#249))" in {
      for {
        metaStore <- newStores()
        _ <- metaStore.insertAppActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(100L),
          4L,
          Some(10L),
        )
        // Extra-side meta row is present, but no last_archived_round yet.
        // Under the TODO(#249) guard, the combined readers use app-only
        // semantics; the extra row is ignored until `extraReady` is flipped
        // to `true` at switch-over.
        _ <- metaStore.insertExtraActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(200L),
          4L,
          None,
        )
        combined <- metaStore.latestRoundWithCompleteAppActivity()
      } yield {
        combined shouldBe Some(10L)
      }
    }

    "return None for latestRoundWithCompleteAppActivity when the extra side is partial and extraReady = true" in {
      // Mirror of the extraReady=false case above — proves the DB reader
      // threads the flag through: with extraReady=true, partial extra state
      // is NOT ignored, so latestComplete comes back as None.
      for {
        metaStore <- newStores(extraReady = () => Future.successful(true))
        _ <- metaStore.insertAppActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(100L),
          4L,
          Some(10L),
        )
        _ <- metaStore.insertExtraActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(200L),
          4L,
          None,
        )
        combined <- metaStore.latestRoundWithCompleteAppActivity()
      } yield {
        combined shouldBe None
      }
    }

    "fail assertCompleteActivity when the extra side is incomplete and extraReady = true" in {
      // Guards the aggregation: when both sides are being ingested, the
      // precondition must refuse rounds where only the app side has caught
      // up. Under extraReady = () => false the combined fallback gives
      // app-only semantics; this case pins the post-switchover behavior.
      for {
        metaStore <- newStores(extraReady = () => Future.successful(true))
        _ <- metaStore.insertAppActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(100L),
          4L,
          Some(10L),
        )
        _ <- metaStore.insertExtraActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(200L),
          4L,
          Some(5L),
        )
        result <- metaStore.assertCompleteActivity(8L).failed
      } yield {
        result.getMessage should include("Incomplete app activity")
        result.getMessage should include(
          "extra: earliest_ingested_round=Some(4), last_archived_round=Some(5)"
        )
      }
    }

    "report CannotProvide for ingestionStatusForRound when either side does" in {
      for {
        metaStore <- newStores()
        // Both meta rows present with earliest_ingested_round = 4, so
        // each side alone reports CannotProvide for round 4 and
        // Undetermined for round 20. The combined result must agree.
        _ <- metaStore.insertAppActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(100L),
          4L,
          None,
        )
        _ <- metaStore.insertExtraActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(200L),
          4L,
          None,
        )
        atEarliest <- metaStore.ingestionStatusForRound(4L)
        beyond <- metaStore.ingestionStatusForRound(20L)
      } yield {
        atEarliest shouldBe RoundIngestionStatus.CannotProvide
        beyond shouldBe RoundIngestionStatus.Undetermined
      }
    }

    "report CannotProvide for ingestionStatusForRound when the extra side is behind" in {
      for {
        metaStore <- newStores()
        // App-side earliest-ingested 4 (so round 20 looks Undetermined
        // on the app side alone). Extra-side earliest-ingested 25 (round
        // 20 is BELOW it → CannotProvide on the extra side). The combined
        // response must adopt extra's CannotProvide.
        _ <- metaStore.insertAppActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(100L),
          4L,
          None,
        )
        _ <- metaStore.insertExtraActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(200L),
          25L,
          None,
        )
        combined <- metaStore.ingestionStatusForRound(20L)
      } yield {
        combined shouldBe RoundIngestionStatus.CannotProvide
      }
    }

    "report Undetermined for ingestionStatusForRound when neither side places the round below its earliest ingested" in {
      for {
        metaStore <- newStores()
        _ <- metaStore.insertAppActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(100L),
          4L,
          None,
        )
        _ <- metaStore.insertExtraActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(200L),
          4L,
          None,
        )
        combined <- metaStore.ingestionStatusForRound(20L)
      } yield {
        combined shouldBe RoundIngestionStatus.Undetermined
      }
    }

    "take the min of startedIngestingAt when both sides have a value" in {
      for {
        metaStore <- newStores()
        _ <- metaStore.insertAppActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(1000L),
          4L,
          None,
        )
        _ <- metaStore.insertExtraActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(500L),
          4L,
          None,
        )
        combined <- metaStore.startedIngestingAt
      } yield {
        combined shouldBe Some(CantonTimestamp.ofEpochMicro(500L))
      }
    }

    "fall back to the single non-None startedIngestingAt when only one side has a meta row" in {
      for {
        metaStore <- newStores()
        _ <- metaStore.insertAppActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(1000L),
          4L,
          None,
        )
        combined <- metaStore.startedIngestingAt
      } yield {
        combined shouldBe Some(CantonTimestamp.ofEpochMicro(1000L))
      }
    }

    // ============ Extra-side meta ownership ============

    "insert a new extra-side meta row on first ensureExtraMetaDBIO" in {
      val startedAt = CantonTimestamp.ofEpochMicro(123456L)
      val earliestRound = 6L
      for {
        metaStore <- newStores()
        result <- runEnsureExtraMeta(metaStore, (startedAt, earliestRound))
        loaded <- metaStore.lookupExtraActivityRecordMeta()
      } yield {
        result shouldBe DbActivityRecordMetaStore.InsertMeta
        val meta = loaded.value
        meta.startedIngestingAt shouldBe startedAt
        meta.earliestIngestedRound shouldBe earliestRound
        meta.lastArchivedRound shouldBe None
      }
    }

    "round-trip a seeded extra-side meta row via insertExtraActivityRecordMetaForTesting + lookup" in {
      for {
        metaStore <- newStores()
        _ <- metaStore.insertExtraActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(999L),
          4L,
          Some(10L),
        )
        loaded <- metaStore.lookupExtraActivityRecordMeta()
      } yield {
        val meta = loaded.value
        meta.startedIngestingAt shouldBe CantonTimestamp.ofEpochMicro(999L)
        meta.earliestIngestedRound shouldBe 4L
        meta.lastArchivedRound shouldBe Some(10L)
      }
    }

    "advance last_archived_round via bumpExtraLastArchivedRoundForTesting" in {
      for {
        metaStore <- newStores()
        _ <- metaStore.insertExtraActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(100L),
          6L,
          None,
        )
        reloadedBefore <- metaStore.lookupExtraActivityRecordMeta()
        _ <- metaStore.bumpExtraLastArchivedRoundForTesting(round = 12L)
        reloadedAfter <- metaStore.lookupExtraActivityRecordMeta()
      } yield {
        reloadedBefore.value.lastArchivedRound shouldBe None
        reloadedAfter.value.lastArchivedRound shouldBe Some(12L)
      }
    }

    // ============ Post-commit memoization hook ============
    // Verify that the flag is only set via the mark helper, not from
    // inside the DBIO; after a positive mark, subsequent ensure calls
    // short-circuit without doing SQL.

    "short-circuit ensureExtraMetaDBIO after markExtraMetaCheckedIfPositive(InsertMeta)" in {
      for {
        metaStore <- newStores()
        // Mark checked WITHOUT first running ensure. If the short-circuit
        // is honoured, the subsequent ensure returns Resume without
        // attempting the insert, leaving the DB row absent.
        _ = metaStore.markExtraMetaCheckedIfPositive(DbActivityRecordMetaStore.InsertMeta)
        result <- runEnsureExtraMeta(metaStore, (CantonTimestamp.ofEpochMicro(100L), 4L))
        loaded <- metaStore.lookupExtraActivityRecordMeta()
      } yield {
        result shouldBe DbActivityRecordMetaStore.Resume
        loaded shouldBe None
      }
    }

    "not mark checked when markExtraMetaCheckedIfPositive is called with DowngradeDetected" in {
      for {
        metaStore <- newStores()
        _ = metaStore.markExtraMetaCheckedIfPositive(
          DbActivityRecordMetaStore.DowngradeDetected(0, 0, 1, 0)
        )
        // Flag should still be false → next ensure runs the insert.
        result <- runEnsureExtraMeta(metaStore, (CantonTimestamp.ofEpochMicro(200L), 5L))
        loaded <- metaStore.lookupExtraActivityRecordMeta()
      } yield {
        result shouldBe DbActivityRecordMetaStore.InsertMeta
        loaded.value.startedIngestingAt shouldBe CantonTimestamp.ofEpochMicro(200L)
      }
    }
  }

  // ============ combinedMeta() DB reader ============
  // Pin that the four values are projected from the right rows:
  // history_id + code/user version on the app side, store_id on the extra
  // side. Combinator semantics are covered by the pure CombinedMeta block
  // below, so this block only exercises the WHERE clauses.

  "combinedMeta()" should {
    "return all four None when neither side has a meta row" in {
      for {
        metaStore <- newStores()
        combined <- metaStore.combinedMeta()
      } yield {
        combined shouldBe DbActivityRecordMetaStore.CombinedMeta.Empty
      }
    }

    "project the app-side values when only the app meta row is present" in {
      for {
        metaStore <- newStores()
        _ <- metaStore.insertAppActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(1000L),
          42L,
          Some(50L),
        )
        combined <- metaStore.combinedMeta()
      } yield {
        combined.appEarliestIngested shouldBe Some(42L)
        combined.appLastArchived shouldBe Some(50L)
        combined.extraEarliestIngested shouldBe None
        combined.extraLastArchived shouldBe None
      }
    }

    "project the extra-side values when only the extra meta row is present" in {
      for {
        metaStore <- newStores()
        _ <- metaStore.insertExtraActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(2000L),
          7L,
          Some(9L),
        )
        combined <- metaStore.combinedMeta()
      } yield {
        combined.appEarliestIngested shouldBe None
        combined.appLastArchived shouldBe None
        combined.extraEarliestIngested shouldBe Some(7L)
        combined.extraLastArchived shouldBe Some(9L)
      }
    }

    "project both sides when both meta rows are present" in {
      for {
        metaStore <- newStores()
        _ <- metaStore.insertAppActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(1000L),
          4L,
          Some(6L),
        )
        _ <- metaStore.insertExtraActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(2000L),
          5L,
          Some(7L),
        )
        combined <- metaStore.combinedMeta()
      } yield {
        combined.appEarliestIngested shouldBe Some(4L)
        combined.appLastArchived shouldBe Some(6L)
        combined.extraEarliestIngested shouldBe Some(5L)
        combined.extraLastArchived shouldBe Some(7L)
      }
    }

    "ignore app meta rows from another history_id" in {
      for {
        metaStore1 <- newStores()
        metaStore2 <- newStores()
        _ <- metaStore2.insertAppActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(1000L),
          10L,
          Some(11L),
        )
        combined <- metaStore1.combinedMeta()
      } yield {
        combined.appEarliestIngested shouldBe None
        combined.appLastArchived shouldBe None
      }
    }

    "use the current code/user version's app meta row when multiple exist" in {
      for {
        metaStore <- newStores()
        _ <- metaStore.insertStaleAppActivityRecordMetaForTesting(
          0,
          0,
          CantonTimestamp.ofEpochMicro(1000L),
          10L,
          Some(15L),
        )
        _ <- metaStore.insertAppActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(2000L),
          20L,
          Some(25L),
        )
        combined <- metaStore.combinedMeta()
      } yield {
        combined.appEarliestIngested shouldBe Some(20L)
        combined.appLastArchived shouldBe Some(25L)
      }
    }

    "ignore extra meta rows from another store_id" in {
      for {
        metaStore1 <- newStores()
        metaStore2 <- newStores()
        _ <- metaStore2.insertExtraActivityRecordMetaForTesting(
          CantonTimestamp.ofEpochMicro(1000L),
          10L,
          Some(11L),
        )
        combined <- metaStore1.combinedMeta()
      } yield {
        combined.extraEarliestIngested shouldBe None
        combined.extraLastArchived shouldBe None
      }
    }
  }

  // ============ CombinedMeta pure combinator ============
  // Pin the merge rules on the pure value class without DB setup, so the
  // per-side-then-max shape cannot be reintroduced silently.

  "CombinedMeta" should {
    import DbActivityRecordMetaStore.CombinedMeta

    "return None for earliestIngested when the app side is None" in {
      CombinedMeta(
        None,
        None,
        Some(4L),
        Some(5L),
        extraReady = true,
      ).earliestIngested shouldBe None
    }

    "pass the app-side earliestIngested through when the extra side is absent" in {
      // Backwards-compat guard: until the extra-activity ingestion pipeline
      // is deployed, the extra-side meta row is never written. Treat its
      // absence as "not required yet" so the merged readers don't halt
      // reward processing on Scans running this code.
      CombinedMeta(
        Some(4L),
        Some(5L),
        None,
        None,
        extraReady = false,
      ).earliestIngested shouldBe Some(4L)
    }

    "take the max of the two earliest_ingested values when both are present" in {
      CombinedMeta(
        Some(4L),
        None,
        Some(6L),
        None,
        extraReady = true,
      ).earliestIngested shouldBe Some(6L)
      CombinedMeta(
        Some(7L),
        None,
        Some(3L),
        None,
        extraReady = true,
      ).earliestIngested shouldBe Some(7L)
    }

    "return None for lastArchived when the app side is None" in {
      CombinedMeta(
        None,
        None,
        Some(5L),
        Some(12L),
        extraReady = true,
      ).lastArchived shouldBe None
    }

    "pass the app-side lastArchived through when the extra side is absent" in {
      // Same backwards-compat guard as earliestIngested.
      CombinedMeta(
        Some(4L),
        Some(10L),
        None,
        None,
        extraReady = false,
      ).lastArchived shouldBe Some(10L)
    }

    "return None for lastArchived when the app side has it but the extra side does not report it yet" in {
      // Extra-side row present but no archived round — merged last_archived
      // is still None (we need both sides archived through the round).
      CombinedMeta(
        Some(4L),
        Some(10L),
        Some(5L),
        None,
        extraReady = true,
      ).lastArchived shouldBe None
    }

    "take the min of the two last_archived values when both are present" in {
      CombinedMeta(
        Some(4L),
        Some(5L),
        Some(6L),
        Some(7L),
        extraReady = true,
      ).lastArchived shouldBe Some(5L)
      CombinedMeta(
        Some(4L),
        Some(12L),
        Some(6L),
        Some(8L),
        extraReady = true,
      ).lastArchived shouldBe Some(8L)
    }

    "return None for earliestComplete when the merged last_archived is below merged earliest_complete" in {
      // Reviewer's worked example: merged ei=6, merged la=5, complete=7.
      CombinedMeta(
        Some(4L),
        Some(5L),
        Some(6L),
        Some(7L),
        extraReady = true,
      ).earliestComplete shouldBe None
    }

    "return the merged earliest_complete when the merged last_archived has reached it" in {
      // Merged ei=4, merged la=10, complete=5, 10 >= 5.
      CombinedMeta(
        Some(3L),
        Some(10L),
        Some(4L),
        Some(12L),
        extraReady = true,
      ).earliestComplete shouldBe Some(5L)
    }

    "treat merged last_archived == merged earliest_complete as the boundary" in {
      // Merged ei=4, merged la=5, complete=5, 5 >= 5.
      CombinedMeta(
        Some(4L),
        Some(5L),
        Some(4L),
        Some(5L),
        extraReady = true,
      ).earliestComplete shouldBe Some(5L)
    }

    "return the merged last_archived for latestComplete when the merged range is non-empty" in {
      CombinedMeta(
        Some(3L),
        Some(10L),
        Some(4L),
        Some(12L),
        extraReady = true,
      ).latestComplete shouldBe Some(10L)
    }

    "return None for latestComplete when the merged range is empty" in {
      CombinedMeta(
        Some(4L),
        Some(5L),
        Some(6L),
        Some(7L),
        extraReady = true,
      ).latestComplete shouldBe None
    }

    "propagate None through earliestComplete / latestComplete when the app side is None" in {
      CombinedMeta(
        None,
        None,
        Some(4L),
        Some(5L),
        extraReady = true,
      ).earliestComplete shouldBe None
      CombinedMeta(
        None,
        None,
        Some(4L),
        Some(5L),
        extraReady = true,
      ).latestComplete shouldBe None
    }

    "pass the app-side earliestComplete / latestComplete through when the extra side is absent (TODO(#249))" in {
      // Under the TODO(#249) guard, extra-side absence is treated as "not
      // required yet": the derived accessors fall back to the app-side values.
      CombinedMeta(
        Some(4L),
        Some(5L),
        None,
        None,
        extraReady = false,
      ).earliestComplete shouldBe Some(5L)
      CombinedMeta(
        Some(4L),
        Some(5L),
        None,
        None,
        extraReady = false,
      ).latestComplete shouldBe Some(5L)
    }

    "report CannotProvide for ingestionStatus when either side places the round below its earliest_ingested" in {
      val meta = CombinedMeta(Some(4L), None, Some(25L), None, extraReady = true)
      meta.ingestionStatus(
        isFirstSv = false,
        round = 20L,
      ) shouldBe RoundIngestionStatus.CannotProvide
      meta.ingestionStatus(
        isFirstSv = true,
        round = 20L,
      ) shouldBe RoundIngestionStatus.CannotProvide
    }

    "report Undetermined for ingestionStatus on a late-joining Scan when the extra side is absent (TODO(#249))" in {
      // With the guard in place, extra absence is not fatal: a late-joining
      // Scan with app ei=4 and round=20 (> ei) returns Undetermined.
      val meta = CombinedMeta(Some(4L), None, None, None, extraReady = false)
      meta.ingestionStatus(
        isFirstSv = false,
        round = 20L,
      ) shouldBe RoundIngestionStatus.Undetermined
    }

    "report Undetermined for ingestionStatus when every side is either beyond its earliest or absent on firstSV" in {
      val both = CombinedMeta(Some(4L), None, Some(4L), None, extraReady = true)
      both.ingestionStatus(
        isFirstSv = false,
        round = 20L,
      ) shouldBe RoundIngestionStatus.Undetermined
      val oneAbsent = CombinedMeta(Some(4L), None, None, None, extraReady = false)
      oneAbsent.ingestionStatus(
        isFirstSv = true,
        round = 20L,
      ) shouldBe RoundIngestionStatus.Undetermined
    }

    "report CannotProvide for ingestionStatus when the app side definitively lacks the round (TODO(#249))" in {
      // With the guard, the app side is authoritative when extra is absent.
      // Round 2 is below app's ei=4, so even firstSV returns CannotProvide:
      // we know we don't have round 2.
      val meta = CombinedMeta(Some(4L), None, None, None, extraReady = false)
      meta.ingestionStatus(
        isFirstSv = true,
        round = 2L,
      ) shouldBe RoundIngestionStatus.CannotProvide
    }
  }

  private val storeCounter = new AtomicLong(1)

  private def newStores(
      versions: DbActivityRecordMetaStore.IngestionVersions =
        DbActivityRecordMetaStore.IngestionVersions(1, 0),
      isFirstSv: Boolean = false,
      // TODO(#249): default returns `false` until the rollout; tests that
      // exercise post-rollout behavior pass `() => Future.successful(true)`.
      extraReady: () => Future[Boolean] = () => Future.successful(false),
  ): Future[DbActivityRecordMetaStore] = {
    val n = storeCounter.getAndIncrement()
    val participantId = mkParticipantId(s"activity-meta-test-$n")
    for {
      kvStore <- ScanKeyValueStore(dsoParty, participantId, storage, loggerFactory)
      updateHistory <- UpdateHistory.create(
        storage,
        migrationId,
        s"activity_meta_test_$n",
        AcsJdbcTypes.StoreMemberId(participantId),
        dsoParty,
        BackfillingRequirement.BackfillingNotRequired,
        internedStringStore(storage),
        kvStore,
        analyzableTimeWindowDuration = AnalyzableTimeWindowConfig.UnlimitedAtw,
        loggerFactory,
        enableImportUpdateBackfill = false,
        HistoryMetrics(NoOpMetricsFactory, migrationId),
        clock,
      )
      _ <- updateHistory.ingestionSink.initialize(mockLedgerConnection())
      extraActivityRecordStore <- ScanExtraActivityRecordStore(
        dsoParty,
        participantId,
        storage,
        loggerFactory,
      )
    } yield new DbActivityRecordMetaStore(
      storage,
      updateHistory,
      extraActivityRecordStore,
      versions,
      isFirstSv,
      extraReady = extraReady,
      loggerFactory,
    )
  }

  private def runEnsureExtraMeta(
      metaStore: DbActivityRecordMetaStore,
      ingestionStart: (CantonTimestamp, Long),
      lastArchivedRoundO: Option[Long] = None,
  ): Future[DbActivityRecordMetaStore.MetaCheckResult] =
    futureUnlessShutdownToFuture(
      storage.underlying.queryAndUpdate(
        metaStore.ensureExtraMetaDBIO(ingestionStart, lastArchivedRoundO),
        "test.ensureExtraMeta",
      )
    )

  override protected def cleanDb(
      storage: DbStorage
  )(implicit traceContext: TraceContext): FutureUnlessShutdown[?] =
    resetAllAppTables(storage)
}
