// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.store
package bulk

import com.daml.metrics.api.noop.NoOpMetricsFactory
import com.digitalasset.canton.config.{NonNegativeDuration, NonNegativeFiniteDuration}
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.topology.SynchronizerId
import com.digitalasset.canton.tracing.TraceContext
import org.apache.pekko.NotUsed
import org.apache.pekko.stream.scaladsl.{Sink, Source}
import org.lfdecentralizedtrust.splice.scan.ScanApp
import org.lfdecentralizedtrust.splice.scan.config.{ScanStorageConfig, UpdateHistoryLoadConfig}
import org.lfdecentralizedtrust.splice.store.{
  HistoryMetrics,
  PageLimit,
  TimestampWithMigrationId,
  TreeUpdateWithMigrationId,
  UpdateHistory,
  UpdateHistoryTestBase,
}
import BulkStorageUpdateEncodingTestUtil.{baseRecordTime, encode, roundTripped}
import UpdateHistoryLoadFromBulkStorage.*
import historystart.{FakeHistoryReadiness, HistoryStart}

import scala.concurrent.Future
import scala.jdk.CollectionConverters.*
import scala.concurrent.duration.*

class UpdateHistoryLoadFromBulkStorageTest extends UpdateHistoryTestBase {

  // Hourly segments, so that a few hours of updates span several segments.
  private val storageConfig = ScanStorageConfig(
    dbAcsSnapshotPeriodHours = 1,
    bulkAcsSnapshotPeriodHours = 1,
    bulkZstdBlockSize = 2000L,
    bulkZstdFrameSize = 10000L,
    bulkMaxFileSize = 25000L,
    zstdCompressionLevel = 3,
  )

  private def at(hours: Int, minutes: Int): CantonTimestamp =
    baseRecordTime add hours.hours add minutes.minutes

  // The history start of the destination: the record time of the ACS it
  // imported, in the middle of a segment.
  private val historyStart = at(3, 15)
  // The destination's first ingested update after its history start
  private val firstIngested = at(3, 30)

  private def segment(fromHour: Int, toHour: Int) = UpdatesSegment(at(fromHour, 0), at(toHour, 0))
  private val genesisSegment = UpdatesSegment(CantonTimestamp.MinValue, at(1, 0))

  "UpdateHistoryLoadFromBulkStorage" should {

    "load all updates before the first ingested one when the analyzable time window is unlimited" in {
      for {
        data <- setupTestData()
        steps <- data.service().mksrc().runWith(Sink.seq)
        _ <- data.assertDestinationHoldsSourceUpdatesAfter(CantonTimestamp.MinValue)
        loaded <- data.progress.readLastLoadedSegment()
        loadComplete <- data.progress.isLoadComplete()
        loading <- data.progressReader.isLoading()
      } yield {
        steps shouldBe Seq(
          SegmentLoaded(genesisSegment, 2),
          SegmentLoaded(segment(1, 2), 2),
          SegmentLoaded(segment(2, 3), 2),
          SegmentLoaded(segment(3, 4), 1),
          Loaded(firstIngested),
        )
        loaded shouldBe Some(segment(3, 4))
        loadComplete shouldBe true
        loading shouldBe false
      }
    }

    "start from the segment containing the start of the analyzable time window" in {
      // The destination ingested up to 04:10, so a window of 150 minutes starts
      // at 01:40.
      for {
        data <- setupTestData(
          destinationAtw = NonNegativeDuration.tryFromDuration(150.minutes)
        )
        steps <- data.service().mksrc().runWith(Sink.seq)
        _ <- data.assertDestinationHoldsSourceUpdatesAfter(at(1, 0))
      } yield steps.headOption shouldBe Some(SegmentLoaded(segment(1, 2), 2))
    }

    "wait for the next segment to be committed" in {
      for {
        data <- setupTestData(committedUpTo = Some(at(2, 0)))
        stepsSoFar = new java.util.concurrent.ConcurrentLinkedQueue[Step]()
        done = data.service().mksrc().runWith(Sink.foreach { step => stepsSoFar.add(step); () })
        _ = eventually() {
          stepsSoFar.asScala should contain(WaitingForSegment(at(2, 0)))
        }
        _ = data.progress.readLastLoadedSegment().futureValue shouldBe Some(segment(1, 2))
        _ = done.isCompleted shouldBe false
        _ = data.progress.isLoadComplete().futureValue shouldBe false
        _ = data.segments.commitUpTo(at(5, 0))
        _ <- done
        _ <- data.assertDestinationHoldsSourceUpdatesAfter(CantonTimestamp.MinValue)
      } yield {
        stepsSoFar.asScala.lastOption shouldBe Some(Loaded(firstIngested))
      }
    }

    "continue after the last loaded segment when restarted" in {
      for {
        data <- setupTestData(committedUpTo = Some(at(3, 0)))
        firstRun <- data
          .service()
          .mksrc()
          .collectWhile { case loaded: SegmentLoaded => loaded }
          .runWith(Sink.seq)
        _ = data.segments.commitUpTo(at(5, 0))
        secondRun <- data.service().mksrc().runWith(Sink.seq)
        _ <- data.assertDestinationHoldsSourceUpdatesAfter(CantonTimestamp.MinValue)
      } yield {
        firstRun.lastOption shouldBe Some(SegmentLoaded(segment(2, 3), 2))
        secondRun shouldBe Seq(SegmentLoaded(segment(3, 4), 1), Loaded(firstIngested))
      }
    }

    "keep loading after the last loaded segment when the analyzable time window has moved past it" in {
      // With a window of 200 minutes, the destination's window starts at
      // 00:50 at first. Its next ingested update, at 06:30, moves it to 03:10,
      // past the end of the segment after the last loaded one. The range to
      // load is fixed by the first loaded segment.
      for {
        data <- setupTestData(
          committedUpTo = Some(at(2, 0)),
          destinationAtw = NonNegativeDuration.tryFromDuration(200.minutes),
        )
        firstRun <- data
          .service()
          .mksrc()
          .collectWhile { case loaded: SegmentLoaded => loaded }
          .runWith(Sink.seq)
        loadCompleteAfterFirstRun <- data.progress.isLoadComplete()
        _ <- data.ingestOnDestinationToo(at(6, 30))
        _ = data.segments.commitUpTo(at(7, 0))
        secondRun <- data.service().mksrc().runWith(Sink.seq)
        loadComplete <- data.progress.isLoadComplete()
        updates <- data.destination.getUpdatesWithoutImportUpdates(None, PageLimit.tryCreate(1000))
      } yield {
        firstRun.lastOption shouldBe Some(SegmentLoaded(segment(1, 2), 2))
        loadCompleteAfterFirstRun shouldBe false
        secondRun shouldBe Seq(
          SegmentLoaded(segment(2, 3), 2),
          SegmentLoaded(segment(3, 4), 1),
          Loaded(firstIngested),
        )
        loadComplete shouldBe true
        updates.map(_.update.update.recordTime) shouldBe Seq(
          at(0, 10),
          at(0, 40),
          at(1, 20),
          at(1, 50),
          at(2, 30),
          at(2, 59),
          historyStart,
          firstIngested,
          at(4, 10),
          at(6, 30),
        )
      }
    }

    "use the current start of the analyzable time window while waiting for the first segment" in {
      // With a window of 200 minutes, it starts at 00:50 while nothing is
      // committed. The destination's next ingested update, at 06:30, moves it
      // to 03:10 before the segments are committed.
      for {
        data <- setupTestData(
          committedUpTo = None,
          destinationAtw = NonNegativeDuration.tryFromDuration(200.minutes),
        )
        stepsSoFar = new java.util.concurrent.ConcurrentLinkedQueue[Step]()
        done = data.service().mksrc().runWith(Sink.foreach { step => stepsSoFar.add(step); () })
        // Waiting with the start before the update below
        _ = eventually() {
          stepsSoFar.asScala should contain(WaitingForSegment(at(0, 50)))
        }
        _ <- data.ingestOnDestinationToo(at(6, 30))
        // Committed once it waits with the new start
        _ = eventually() {
          stepsSoFar.asScala should contain(WaitingForSegment(at(3, 10)))
        }
        _ = data.segments.commitUpTo(at(5, 0))
        _ <- done
      } yield {
        val steps = stepsSoFar.asScala.toSeq
        steps.collect { case loaded: SegmentLoaded => loaded } shouldBe Seq(
          SegmentLoaded(segment(3, 4), 1)
        )
        steps.lastOption shouldBe Some(Loaded(firstIngested))
      }
    }

    "continue after a restart without waiting for the start of the analyzable time window" in {
      // After a restart, the destination knows no start of the window until
      // it ingests its next update; the segments after the last loaded one
      // do not depend on it.
      val atw = NonNegativeDuration.tryFromDuration(200.minutes)
      for {
        data <- setupTestData(committedUpTo = Some(at(2, 0)), destinationAtw = atw)
        firstRun <- data
          .service()
          .mksrc()
          .collectWhile { case loaded: SegmentLoaded => loaded }
          .runWith(Sink.seq)
        restarted <- data.restarted(atw)
        _ = data.segments.commitUpTo(at(5, 0))
        secondRun <- restarted.service().mksrc().runWith(Sink.seq)
      } yield {
        firstRun.lastOption shouldBe Some(SegmentLoaded(segment(1, 2), 2))
        secondRun shouldBe Seq(
          SegmentLoaded(segment(2, 3), 2),
          SegmentLoaded(segment(3, 4), 1),
          Loaded(firstIngested),
        )
      }
    }

    "load the earlier segments when restarted with a longer analyzable time window after the load is complete" in {
      // The destination ingested up to 04:10, so a window of 150 minutes
      // starts at 01:40: the load starts with the segment from 01:00. With
      // the longer window it runs again from genesis, up to the earliest
      // update it holds, at 01:20.
      for {
        data <- setupTestData(destinationAtw = NonNegativeDuration.tryFromDuration(150.minutes))
        firstRun <- data.service().mksrc().runWith(Sink.seq)
        widened <- data.restarted(NonNegativeDuration.tryFromDuration(Duration.Inf))
        secondRun <- widened.service().mksrc().runWith(Sink.seq)
        loadComplete <- widened.progress.isLoadComplete()
        _ <- widened.assertDestinationHoldsSourceUpdatesAfter(CantonTimestamp.MinValue)
      } yield {
        firstRun.headOption shouldBe Some(SegmentLoaded(segment(1, 2), 2))
        secondRun shouldBe Seq(
          SegmentLoaded(genesisSegment, 2),
          SegmentLoaded(segment(1, 2), 0),
          Loaded(at(1, 20)),
        )
        loadComplete shouldBe true
      }
    }

    "load what was pruned since when restarted with a longer analyzable time window after the load is complete" in {
      // After the load, everything before 04:00 goes, as update history
      // pruning drops it: also what the destination ingested itself at 03:30.
      for {
        data <- setupTestData(destinationAtw = NonNegativeDuration.tryFromDuration(150.minutes))
        _ <- data.service().mksrc().runWith(Sink.seq)
        _ <- data.destination.deleteEarlierUpdates(TimestampWithMigrationId(at(4, 0), migration1))
        widened <- data.restarted(NonNegativeDuration.tryFromDuration(Duration.Inf))
        secondRun <- widened.service().mksrc().runWith(Sink.seq)
        loadComplete <- widened.progress.isLoadComplete()
        _ <- widened.assertDestinationHoldsSourceUpdatesAfter(CantonTimestamp.MinValue)
      } yield {
        secondRun shouldBe Seq(
          SegmentLoaded(genesisSegment, 2),
          SegmentLoaded(segment(1, 2), 2),
          SegmentLoaded(segment(2, 3), 2),
          SegmentLoaded(segment(3, 4), 2),
          SegmentLoaded(segment(4, 5), 0),
          Loaded(at(4, 10)),
        )
        loadComplete shouldBe true
      }
    }

    "load the earlier segments when a Scan with history from genesis is restarted with a longer analyzable time window" in {
      // The destination holds its updates from 03:30 on only, as after
      // update history pruning.
      for {
        data <- setupTestData(
          start = Some(HistoryStart.Genesis),
          destinationAtw = NonNegativeDuration.tryFromDuration(150.minutes),
        )
        firstRun <- data.service().mksrc().runWith(Sink.seq)
        widened <- data.restarted(NonNegativeDuration.tryFromDuration(Duration.Inf))
        secondRun <- widened.service().mksrc().runWith(Sink.seq)
        loadComplete <- widened.progress.isLoadComplete()
        _ <- widened.assertDestinationHoldsSourceUpdatesAfter(CantonTimestamp.MinValue)
      } yield {
        firstRun shouldBe Seq(NothingToLoad)
        secondRun shouldBe Seq(
          SegmentLoaded(genesisSegment, 2),
          SegmentLoaded(segment(1, 2), 2),
          SegmentLoaded(segment(2, 3), 2),
          SegmentLoaded(segment(3, 4), 1),
          Loaded(firstIngested),
        )
        loadComplete shouldBe true
      }
    }

    "do nothing when a complete load has no analyzable time window recorded, and record it" in {
      val atw = NonNegativeDuration.tryFromDuration(150.minutes)
      for {
        data <- setupTestData(destinationAtw = atw)
        _ <- data.service().mksrc().runWith(Sink.seq)
        _ <- data.progressReader.kvProvider.store
          .deleteKey("update_history_from_bulk_storage_window")
        restarted <- data.restarted(atw)
        secondRun <- restarted.service().mksrc().runWith(Sink.seq)
        widened <- data.restarted(NonNegativeDuration.tryFromDuration(Duration.Inf))
        thirdRun <- widened.service().mksrc().runWith(Sink.seq)
      } yield {
        secondRun shouldBe Seq(AlreadyLoaded)
        thirdRun.headOption shouldBe Some(SegmentLoaded(genesisSegment, 2))
      }
    }

    "skip the segments before a shorter analyzable time window set during the load" in {
      // With an unlimited window the load starts at genesis. After a restart
      // with a window of 200 minutes and an update ingested at 06:30, the
      // window starts at 03:10: the segment from 02:00 is not loaded.
      for {
        data <- setupTestData(committedUpTo = Some(at(2, 0)))
        firstRun <- data
          .service()
          .mksrc()
          .collectWhile { case loaded: SegmentLoaded => loaded }
          .runWith(Sink.seq)
        narrowed <- data.restarted(NonNegativeDuration.tryFromDuration(200.minutes))
        _ <- narrowed.ingestOnDestinationToo(at(6, 30))
        _ = data.segments.commitUpTo(at(7, 0))
        secondRun <- narrowed.service().mksrc().runWith(Sink.seq)
        loadComplete <- narrowed.progress.isLoadComplete()
      } yield {
        firstRun shouldBe Seq(SegmentLoaded(genesisSegment, 2), SegmentLoaded(segment(1, 2), 2))
        secondRun.collect { case loaded: SegmentLoaded => loaded } shouldBe Seq(
          SegmentLoaded(segment(3, 4), 1)
        )
        secondRun.lastOption shouldBe Some(Loaded(firstIngested))
        loadComplete shouldBe true
      }
    }

    "load the earlier segments, and leave no gap, when a longer analyzable time window is set during the load" in {
      // With a window of 150 minutes the load starts with the segment from
      // 01:00, and stops after it, as nothing later is committed yet. After
      // a restart with an unlimited window, it starts again from genesis and
      // goes on after 02:00.
      for {
        data <- setupTestData(
          committedUpTo = Some(at(2, 0)),
          destinationAtw = NonNegativeDuration.tryFromDuration(150.minutes),
        )
        firstRun <- data
          .service()
          .mksrc()
          .collectWhile { case loaded: SegmentLoaded => loaded }
          .runWith(Sink.seq)
        widened <- data.restarted(NonNegativeDuration.tryFromDuration(Duration.Inf))
        _ = data.segments.commitUpTo(at(5, 0))
        secondRun <- widened.service().mksrc().runWith(Sink.seq)
        loadComplete <- widened.progress.isLoadComplete()
        _ <- widened.assertDestinationHoldsSourceUpdatesAfter(CantonTimestamp.MinValue)
      } yield {
        firstRun shouldBe Seq(SegmentLoaded(segment(1, 2), 2))
        secondRun shouldBe Seq(
          SegmentLoaded(genesisSegment, 2),
          SegmentLoaded(segment(1, 2), 0),
          SegmentLoaded(segment(2, 3), 2),
          SegmentLoaded(segment(3, 4), 1),
          Loaded(firstIngested),
        )
        loadComplete shouldBe true
      }
    }

    "do nothing when restarted with the same analyzable time window after the load is complete" in {
      val atw = NonNegativeDuration.tryFromDuration(150.minutes)
      for {
        data <- setupTestData(destinationAtw = atw)
        _ <- data.service().mksrc().runWith(Sink.seq)
        restarted <- data.restarted(atw)
        secondRun <- restarted.service().mksrc().runWith(Sink.seq)
      } yield secondRun shouldBe Seq(AlreadyLoaded)
    }

    "insert nothing twice when a loaded segment is loaded again" in {
      for {
        data <- setupTestData()
        // Stopped before the load is complete
        firstRun <- data.service().mksrc().take(4).runWith(Sink.seq)
        // As if it had stopped after inserting the segments after this one,
        // but before recording them as loaded
        _ <- data.progress.persistLastLoadedSegment(segment(1, 2))
        loadCompleteAfterFirstRun <- data.progress.isLoadComplete()
        steps <- data.service().mksrc().runWith(Sink.seq)
        _ <- data.assertDestinationHoldsSourceUpdatesAfter(CantonTimestamp.MinValue)
        loadComplete <- data.progress.isLoadComplete()
      } yield {
        firstRun.lastOption shouldBe Some(SegmentLoaded(segment(3, 4), 1))
        loadCompleteAfterFirstRun shouldBe false
        steps shouldBe Seq(
          SegmentLoaded(segment(2, 3), 0),
          SegmentLoaded(segment(3, 4), 0),
          Loaded(firstIngested),
        )
        loadComplete shouldBe true
      }
    }

    "do nothing when restarted after the load is complete" in {
      // The destination ingested up to 04:10, so a window of 30 minutes starts
      // at 03:40, after the end of the load at 03:30: it is complete without
      // loading a segment. Before it was recorded as complete, a restart
      // deleted the updates before the end of the load again.
      for {
        data <- setupTestData(destinationAtw = NonNegativeDuration.tryFromDuration(30.minutes))
        firstRun <- data.service().mksrc().runWith(Sink.seq)
        _ <- data.loadOnDestination(at(2, 30))
        secondRun <- data.service().mksrc().runWith(Sink.seq)
        updates <- data.destination.getUpdatesWithoutImportUpdates(None, PageLimit.tryCreate(1000))
      } yield {
        firstRun shouldBe Seq(Loaded(firstIngested))
        secondRun shouldBe Seq(AlreadyLoaded)
        updates.map(_.update.update.recordTime) should contain(at(2, 30))
      }
    }

    "count a load turned off before it completed as incomplete but not loading, and one never started as complete" in {
      for {
        data <- setupTestData(committedUpTo = Some(at(2, 0)))
        turnedOff = new ProgressReader(data.progressReader.kvProvider, loadRuns = false)
        loadCompleteNeverStarted <- turnedOff.isLoadComplete()
        _ <- data
          .service()
          .mksrc()
          .collectWhile { case loaded: SegmentLoaded => loaded }
          .runWith(Sink.seq)
        loadCompleteTurnedOff <- turnedOff.isLoadComplete()
        loadingTurnedOff <- turnedOff.isLoading()
        loadingWhileRunning <- data.progressReader.isLoading()
      } yield {
        loadCompleteNeverStarted shouldBe true
        loadCompleteTurnedOff shouldBe false
        loadingTurnedOff shouldBe false
        loadingWhileRunning shouldBe true
      }
    }

    "load everything again when restarted from scratch with another batch size" in {
      for {
        data <- setupTestData()
        _ <- data.service(batchSize = 1).mksrc().runWith(Sink.seq)
        _ <- data.progress.reset()
        steps <- data.service(batchSize = 3).mksrc().runWith(Sink.seq)
        _ <- data.assertDestinationHoldsSourceUpdatesAfter(CantonTimestamp.MinValue)
      } yield steps.collect { case SegmentLoaded(_, inserted) => inserted }.sum shouldBe 7
    }

    "replace the updates the destination stored itself before its first ingested update" in {
      // The destination also holds the update at 02:59, and one of its own at
      // 03:05, like the import of the ACS when it joined.
      for {
        data <- setupTestData(destinationHoldsOwnUpdatesBeforeHistoryStart = true)
        steps <- data.service(batchSize = 2).mksrc().runWith(Sink.seq)
        _ <- data.assertDestinationHoldsSourceUpdatesAfter(CantonTimestamp.MinValue)
      } yield steps should contain(SegmentLoaded(segment(2, 3), 2))
    }

    "load up to its first own segment when its first ingested update is later" in {
      // The destination ingested nothing between its history start and 04:10,
      // e.g. after its participant was pruned. Its own segments start at
      // 04:00, where the load ends: they are committed only if they hold the
      // update at 04:05 that it lacks.
      for {
        data <- setupTestData(
          destinationIngestsFrom = at(4, 10),
          sourceOnlyUpdateAt = Some(at(4, 5)),
        )
        steps <- data.service().mksrc().runWith(Sink.seq)
        updates <- data.destination.getUpdatesWithoutImportUpdates(None, PageLimit.tryCreate(1000))
      } yield {
        steps.takeRight(2) shouldBe Seq(
          SegmentLoaded(segment(3, 4), 2),
          Loaded(at(4, 0).immediateSuccessor),
        )
        updates.map(_.update.update.recordTime) should not contain at(4, 5)
      }
    }

    "load an update at the start of its first own segment when its first ingested update is later" in {
      // The update at 04:00 is in the segment 03:00-04:00, which the
      // destination's peers committed; its own segments start after it.
      for {
        data <- setupTestData(
          destinationIngestsFrom = at(4, 10),
          sourceOnlyUpdateAt = Some(at(4, 0)),
        )
        steps <- data.service().mksrc().runWith(Sink.seq)
        _ <- data.assertDestinationHoldsSourceUpdatesAfter(CantonTimestamp.MinValue)
      } yield steps.takeRight(2) shouldBe Seq(
        SegmentLoaded(segment(3, 4), 3),
        Loaded(at(4, 0).immediateSuccessor),
      )
    }

    "keep loading up to the recorded end after a restart past loaded updates after the history start" in {
      // The destination ingests from 04:10 on, so the load ends at 04:00, its
      // first own segment, and loads the updates at 03:20 and 03:30 after its
      // history start. With the update at 03:20 loaded before a restart, the
      // earliest stored update after the history start is that one, but the
      // load still goes on up to 04:00.
      for {
        data <- setupTestData(
          committedUpTo = Some(at(3, 0)),
          destinationIngestsFrom = at(4, 10),
          sourceOnlyUpdateAt = Some(at(3, 20)),
        )
        firstRun <- data
          .service()
          .mksrc()
          .collectWhile { case loaded: SegmentLoaded => loaded }
          .runWith(Sink.seq)
        _ <- data.loadOnDestination(at(3, 20))
        _ = data.segments.commitUpTo(at(5, 0))
        secondRun <- data.service().mksrc().runWith(Sink.seq)
        _ <- data.assertDestinationHoldsSourceUpdatesAfter(CantonTimestamp.MinValue)
      } yield {
        firstRun.lastOption shouldBe Some(SegmentLoaded(segment(2, 3), 2))
        secondRun shouldBe Seq(SegmentLoaded(segment(3, 4), 2), Loaded(at(4, 0).immediateSuccessor))
      }
    }

    "load the updates of an earlier migration, keeping the import updates of the current one" in {
      for {
        data <- setupTestData(destinationMigratesAfterIngesting = true)
        steps <- data.service().mksrc().runWith(Sink.seq)
        sourceUpdates <- data.source.getAllUpdates(None, PageLimit.tryCreate(1000))
        updates <- data.destination.getAllUpdates(None, PageLimit.tryCreate(1000))
      } yield {
        steps.lastOption shouldBe Some(Loaded(firstIngested))
        updates.map(u => (u.migrationId, u.update.update.recordTime)) shouldBe
          sourceUpdates.map(u => (u.migrationId, u.update.update.recordTime)) ++ Seq(
            (migration2, CantonTimestamp.MinValue),
            (migration2, at(5, 0)),
          )
      }
    }

    "wait for the first ingested update after the history start" in {
      for {
        data <- setupTestData(destinationIngestsFrom = at(6, 0))
        steps <- data.service().mksrc().take(2).runWith(Sink.seq)
      } yield steps.distinct shouldBe Seq(
        Waiting(s"this Scan to ingest its first update after its history start $historyStart")
      )
    }

    "load nothing when the history starts at genesis" in {
      for {
        data <- setupTestData(start = Some(HistoryStart.Genesis))
        steps <- data.service().mksrc().runWith(Sink.seq)
        updates <- data.destination.getUpdatesWithoutImportUpdates(None, PageLimit.tryCreate(1000))
        loadComplete <- data.progress.isLoadComplete()
      } yield {
        steps shouldBe Seq(NothingToLoad)
        updates.map(_.update.update.recordTime) shouldBe Seq(at(3, 30), at(4, 10))
        loadComplete shouldBe true
      }
    }

    "wait for the history start to be determined" in {
      for {
        data <- setupTestData(start = None)
        steps <- data.service().mksrc().take(2).runWith(Sink.seq)
      } yield steps.distinct shouldBe Seq(
        Waiting("the history start of this Scan to be determined")
      )
    }
  }

  "ScanApp.historyBackfillingOffBecause" should {
    "turn update history backfilling from peers off for legacy data, and for loading on any SV but the founding SV" in {
      val cases = for {
        isFoundingSv <- Seq(false, true)
        updateHistoryLoadEnabled <- Seq(false, true)
        hasLegacyUpdateHistory <- Seq(false, true)
      } yield (isFoundingSv, updateHistoryLoadEnabled, hasLegacyUpdateHistory)
      cases.foreach { case c @ (isFoundingSv, updateHistoryLoadEnabled, hasLegacyUpdateHistory) =>
        withClue(s"(isFoundingSv, updateHistoryLoadEnabled, hasLegacyUpdateHistory) = $c: ") {
          ScanApp
            .historyBackfillingOffBecause(
              isFoundingSv = isFoundingSv,
              updateHistoryLoadEnabled = updateHistoryLoadEnabled,
              hasLegacyUpdateHistory = hasLegacyUpdateHistory,
            )
            .isDefined shouldBe (hasLegacyUpdateHistory || (updateHistoryLoadEnabled && !isFoundingSv))
        }
      }
      succeed
    }
  }

  "UpdateHistoryLoadFromBulkStorage.offBecause" should {
    "turn the load off on an SV with update history from before the cutover to partitioned tables" in {
      UpdateHistoryLoadFromBulkStorage.offBecause(hasLegacyUpdateHistory = true) shouldBe defined
      UpdateHistoryLoadFromBulkStorage.offBecause(hasLegacyUpdateHistory = false) shouldBe None
    }
  }

  "UpdateHistoryLoadConfig" should {
    "reject values that would stop or spin the loading" in {
      an[IllegalArgumentException] should be thrownBy UpdateHistoryLoadConfig(
        batchSize = 0
      )
      an[IllegalArgumentException] should be thrownBy UpdateHistoryLoadConfig(
        maxLineBytes = 0
      )
      an[IllegalArgumentException] should be thrownBy UpdateHistoryLoadConfig(
        pollingInterval = NonNegativeFiniteDuration.Zero
      )
    }
  }

  "InsertBatch.batchesFromUpdates" should {
    "split updates where the migration id or the synchronizer changes, keeping the order" in {
      def update(migrationId: Long, contract: Int, synchronizer: SynchronizerId = domain1) =
        TreeUpdateWithMigrationId(
          UpdateHistory.UpdateHistoryResponse(
            org.lfdecentralizedtrust.splice.environment.ledger.api.TransactionTreeUpdate(
              mkCreateTx(
                1,
                Seq(appRewardCoupon(0, party1, contractId = validContractId(contract))),
                defaultEffectiveAt,
                Seq(party1),
                synchronizer,
                "",
              )
            ),
            synchronizer,
          ),
          migrationId,
        )
      val updates =
        Seq(update(1, 1), update(1, 2), update(2, 3), update(2, 4, domain2), update(1, 5))
      InsertBatch
        .batchesFromUpdates(updates)
        .map(b => (b.migrationId, b.synchronizerId, b.updates.size)) shouldBe Seq(
        (1L, domain1, 2),
        (2L, domain1, 1),
        (2L, domain2, 1),
        (1L, domain1, 1),
      )
    }
  }

  /** The committed segments of the source history, as bulk storage would hold
    * them: the segments that have updates, ending at the bulk snapshot times of
    * `storageConfig`, each update encoded and decoded as when it is read from
    * bulk storage.
    */
  private final class SourceSegments(
      source: UpdateHistory,
      initiallyCommittedUpTo: Option[CantonTimestamp],
  ) extends CommittedSegments {
    @volatile private var committed: Option[CantonTimestamp] = initiallyCommittedUpTo

    def commitUpTo(upTo: CantonTimestamp): Unit = committed = Some(upTo)

    private def sourceUpdates: Future[Seq[TreeUpdateWithMigrationId]] =
      source.getUpdatesWithoutImportUpdates(None, PageLimit.tryCreate(1000))

    private def segmentOf(recordTime: CantonTimestamp, first: CantonTimestamp): UpdatesSegment = {
      val genesisEnd = storageConfig.computeBulkSnapshotTimeAfter(first)
      if (recordTime <= genesisEnd) UpdatesSegment(CantonTimestamp.MinValue, genesisEnd)
      else {
        val to = storageConfig.computeBulkSnapshotTimeAfter(recordTime.minusSeconds(1))
        UpdatesSegment(to.minusSeconds(3600), to)
      }
    }

    override def firstSegmentAfter(after: CantonTimestamp)(implicit
        tc: TraceContext
    ): Future[Option[UpdatesSegment]] =
      sourceUpdates.map { updates =>
        val recordTimes = updates.map(_.update.update.recordTime)
        recordTimes.headOption.flatMap { first =>
          recordTimes
            .map(segmentOf(_, first))
            .distinct
            .filter(s => s.toTimestamp > after && committed.exists(_ >= s.toTimestamp))
            .minByOption(_.fromTimestamp)
        }
      }

    override def committedUpTo()(implicit tc: TraceContext): Future[Option[CantonTimestamp]] =
      Future.successful(committed)

    override def updates(segment: UpdatesSegment)(implicit
        traceContext: TraceContext
    ): Source[TreeUpdateWithMigrationId, NotUsed] =
      Source.future(sourceUpdates).mapConcat { updates =>
        updates
          .filter { u =>
            val recordTime = u.update.update.recordTime
            recordTime > segment.fromTimestamp && recordTime <= segment.toTimestamp
          }
          .map(roundTripped)
      }
  }

  private case class TestData(
      source: UpdateHistory,
      destination: UpdateHistory,
      segments: SourceSegments,
      progressReader: ProgressReader,
      progress: Progress,
      start: Option[HistoryStart],
  ) {
    def service(batchSize: Int = 500): UpdateHistoryLoadFromBulkStorage =
      new UpdateHistoryLoadFromBulkStorage(
        UpdateHistoryLoadConfig(
          enabled = true,
          pollingInterval = NonNegativeFiniteDuration.ofMillis(100),
          batchSize = batchSize,
        ),
        storageConfig,
        destination,
        segments,
        new FakeHistoryReadiness(start = start),
        progress,
        HistoryMetrics(NoOpMetricsFactory, migration1).BulkStorage.updateHistoryLoadedUpdates,
        loggerFactory,
      )

    /** As after a restart of the destination's Scan: a new instance of its
      * update history, which has ingested nothing since.
      */
    def restarted(analyzableTimeWindow: NonNegativeDuration): Future[TestData] = {
      val restartedDestination =
        mkStore(participantId = participant2, analyzableTimeWindowDuration = analyzableTimeWindow)
      initStore(restartedDestination, timeStart = at(0, 0), partitionRunwayDays = 1)
        .map(_ => copy(destination = restartedDestination))
    }

    /** Inserts the source's update at `recordTime` into the destination, as
      * the load does.
      */
    def loadOnDestination(recordTime: CantonTimestamp): Future[Unit] =
      for {
        updates <- source.getUpdatesWithoutImportUpdates(None, PageLimit.tryCreate(1000))
        update = updates
          .find(_.update.update.recordTime == recordTime)
          .getOrElse(fail(s"No source update at $recordTime"))
        _ <- destination.destinationHistory.insert(
          update.migrationId,
          update.update.synchronizerId,
          Seq(update.update),
        )
      } yield ()

    /** A create on both histories, ingested live by the destination. */
    def ingestOnDestinationToo(recordTime: CantonTimestamp): Future[Unit] =
      createMulti(
        domain1,
        validContractId(13),
        validOffset(13),
        party1,
        Seq(source, destination),
        recordTime,
      ).map(_ => ())

    /** The destination holds the source's updates with record times after
      * `after`, and nothing else.
      */
    def assertDestinationHoldsSourceUpdatesAfter(after: CantonTimestamp) =
      for {
        sourceUpdates <- source.getUpdatesWithoutImportUpdates(None, PageLimit.tryCreate(1000))
        destinationUpdates <- destination.getUpdatesWithoutImportUpdates(
          None,
          PageLimit.tryCreate(1000),
        )
      } yield destinationUpdates.map(encode) shouldBe sourceUpdates
        .filter(_.update.update.recordTime > after)
        .map(encode)
  }

  /** The updates of the source, and which the destination holds:
    *
    *  - 00:10, 00:40: creates (the genesis segment)
    *  - 01:20: an unassignment
    *  - 01:50: an assignment
    *  - 02:30: a create
    *  - 02:59: a create, on the destination too with
    *    `destinationHoldsOwnUpdatesBeforeHistoryStart`
    *  - 03:05: with `destinationHoldsOwnUpdatesBeforeHistoryStart`, a create on
    *    the destination only, like the import of the ACS when it joined
    *  - 03:15: the destination's history start; a create
    *  - 03:30: a create, the destination's first ingested update
    *  - 04:10: a create
    *
    * With `sourceOnlyUpdateAt`, the source also holds a create then, which the
    * destination does not ingest. With `destinationMigratesAfterIngesting`,
    * the destination is that of the next migration, after a hard migration
    * following 04:10: it holds the import update of the create at 04:10, and
    * a create at 05:00.
    *
    * The destination holds the updates from `destinationIngestsFrom` on.
    */
  private def setupTestData(
      start: Option[HistoryStart] = Some(HistoryStart.From(historyStart)),
      committedUpTo: Option[CantonTimestamp] = Some(at(5, 0)),
      destinationAtw: NonNegativeDuration =
        NonNegativeDuration.tryFromDuration(scala.concurrent.duration.Duration.Inf),
      destinationIngestsFrom: CantonTimestamp = firstIngested,
      destinationHoldsOwnUpdatesBeforeHistoryStart: Boolean = false,
      sourceOnlyUpdateAt: Option[CantonTimestamp] = None,
      destinationMigratesAfterIngesting: Boolean = false,
  ): Future[TestData] = {
    val source = mkStore(participantId = participant1)
    val destination =
      mkStore(participantId = participant2, analyzableTimeWindowDuration = destinationAtw)
    def createOnDestinationToo(i: Int, offset: Int, recordTime: CantonTimestamp) =
      createMulti(
        domain1,
        validContractId(i),
        validOffset(offset),
        party1,
        Seq(source, destination),
        recordTime,
      )
    // Offsets follow record times: 8 before the first ingested update, 11
    // after it.
    def createSourceOnly(recordTime: CantonTimestamp) = {
      val offset = if (recordTime < firstIngested) 8 else 11
      create(domain1, validContractId(11), validOffset(offset), party1, source, recordTime)
        .map(_ => ())
    }
    def createLive(i: Int, offset: Int, recordTime: CantonTimestamp) =
      if (recordTime >= destinationIngestsFrom) createOnDestinationToo(i, offset, recordTime)
      else create(domain1, validContractId(i), validOffset(offset), party1, source, recordTime)
    for {
      // The partitioned tables are shared, so this creates the day's partitions
      // for both histories.
      _ <- initStore(source, timeStart = at(0, 0), partitionRunwayDays = 1)
      _ <- initStore(destination, timeStart = at(0, 0), partitionRunwayDays = 1)
      _ <- create(domain1, validContractId(1), validOffset(1), party1, source, at(0, 10))
      _ <- create(domain1, validContractId(2), validOffset(2), party1, source, at(0, 40))
      _ <- unassign(
        domain1,
        domain2,
        validContractId(2),
        validOffset(3),
        party1,
        0,
        "rid",
        source,
        at(1, 20),
      )
      _ <- assign(
        domain2,
        domain1,
        validContractId(2),
        validOffset(4),
        party1,
        0,
        "rid",
        source,
        at(1, 50),
      )
      _ <- create(domain1, validContractId(3), validOffset(5), party1, source, at(2, 30))
      _ <-
        if (destinationHoldsOwnUpdatesBeforeHistoryStart)
          for {
            _ <- createOnDestinationToo(6, 6, at(2, 59))
            _ <- create(domain1, validContractId(10), validOffset(7), party1, destination, at(3, 5))
          } yield ()
        else
          create(domain1, validContractId(6), validOffset(6), party1, source, at(2, 59)).map(_ =>
            ()
          )
      _ <- create(domain1, validContractId(7), validOffset(7), party1, source, historyStart)
      _ <- sourceOnlyUpdateAt.filter(_ < firstIngested).fold(Future.unit)(createSourceOnly)
      _ <- createLive(8, 9, firstIngested)
      _ <- sourceOnlyUpdateAt.filter(_ >= firstIngested).fold(Future.unit)(createSourceOnly)
      lastCreate <- createLive(12, 12, at(4, 10))
      migrated <-
        if (destinationMigratesAfterIngesting) {
          val migrated = mkStore(
            participantId = participant2,
            domainMigrationId = migration2,
            analyzableTimeWindowDuration = destinationAtw,
          )
          for {
            _ <- initStore(migrated, timeStart = at(0, 0), partitionRunwayDays = 1)
            _ <- importUpdate(lastCreate, validOffset(1), migrated)
            _ <- create(domain1, validContractId(14), validOffset(2), party1, migrated, at(5, 0))
          } yield Some(migrated)
        } else Future.successful(None)
      kvProvider <- ScanKeyValueStore(
        dsoParty = dsoParty,
        participantId = participant2,
        storage,
        loggerFactory,
      ).map(new ScanKeyValueProvider(_, loggerFactory))
      progressReader = new ProgressReader(kvProvider, loadRuns = true)
    } yield TestData(
      source,
      migrated.getOrElse(destination),
      new SourceSegments(source, committedUpTo),
      progressReader,
      new Progress(
        progressReader,
        HistoryMetrics(NoOpMetricsFactory, migration1).BulkStorage.updateHistoryLoadedUpTo,
        loggerFactory,
      ),
      start,
    )
  }
}
