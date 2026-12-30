// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.automation

import com.daml.metrics.api.noop.NoOpMetricsFactory
import com.digitalasset.canton.concurrent.FutureSupervisor
import com.digitalasset.canton.config.NonNegativeDuration
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.time.SimClock
import com.digitalasset.canton.tracing.TraceContext
import com.digitalasset.canton.util.MonadUtil
import org.lfdecentralizedtrust.splice.automation.{TriggerContext, TriggerEnabledSynchronization}
import org.lfdecentralizedtrust.splice.config.AutomationConfig
import org.lfdecentralizedtrust.splice.environment.RetryProvider
import org.lfdecentralizedtrust.splice.scan.store.AcsSnapshotStore
import org.lfdecentralizedtrust.splice.scan.store.AcsSnapshotStore.AcsSnapshot
import org.lfdecentralizedtrust.splice.scan.store.bulk.{BulkObjectKind, BulkStorageReader}
import org.lfdecentralizedtrust.splice.scan.store.dsorulesbackfilling.DsoRulesBackfillingStore
import org.lfdecentralizedtrust.splice.scan.store.historystart.{
  FakeHistoryReadiness,
  HistoryReadiness,
  HistoryStart,
}
import org.lfdecentralizedtrust.splice.scan.store.votesbackfilling.VotesBackfillingStore
import org.lfdecentralizedtrust.splice.store.{UpdateHistory, UpdateHistoryTestBase}
import slick.jdbc.canton.ActionBasedSQLInterpolation.Implicits.actionBasedSQLInterpolationCanton

import java.time.{Duration, LocalDate, ZoneOffset}
import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.Future
import scala.concurrent.duration.*

class PruneUpdateHistoryTriggerStoreTest extends UpdateHistoryTestBase {

  private val day0 = LocalDate.ofInstant(CantonTimestamp.Epoch.toInstant, ZoneOffset.UTC)
  private def daysAfter(days: Long) = CantonTimestamp.Epoch.plus(Duration.ofDays(days))

  private val legacyTables = Seq(
    "update_history_transactions_legacy",
    "update_history_creates_legacy",
    "update_history_exercises_legacy",
    "update_history_assignments_legacy",
    "update_history_unassignments_legacy",
  )

  /** The trigger prunes nothing while legacy tables exist, which the test
    * database has.
    */
  private def withoutLegacyTables[T](f: => Future[T]): Future[T] = {
    def rename(from: String => String, to: String => String) =
      MonadUtil.sequentialTraverse(legacyTables) { table =>
        storage.underlying
          .update(
            sqlu"alter table #${from(table)} rename to #${to(table)}",
            "renameLegacyTable",
          )
          .failOnShutdown
      }
    val hidden = (table: String) => s"${table}_hidden"
    rename(identity, hidden).flatMap(_ =>
      f.transformWith(r => rename(hidden, identity).transform(_ => r))
    )
  }

  private def mkTrigger(
      store: UpdateHistory,
      readiness: HistoryReadiness,
      dsoRulesBackfilled: => Boolean = true,
      votesBackfilled: => Boolean = true,
  ) = {
    val clock = new SimClock(loggerFactory = loggerFactory)
    val dsoRulesStore = mock[DsoRulesBackfillingStore]
    when(dsoRulesStore.isBackfillingComplete()(any[TraceContext]))
      .thenAnswer((_: TraceContext) => Future.successful(dsoRulesBackfilled))
    val votesStore = mock[VotesBackfillingStore]
    when(votesStore.isBackfillingComplete()(any[TraceContext]))
      .thenAnswer((_: TraceContext) => Future.successful(votesBackfilled))
    val bulkStorage = mock[BulkStorageReader]
    when(bulkStorage.getCommittedProgressTimestamp(Some(BulkObjectKind.Updates)))
      .thenReturn(Future.successful(daysAfter(30)))
    val acsSnapshotStore = mock[AcsSnapshotStore]
    when(
      acsSnapshotStore.lookupSnapshotAtOrBefore(
        eqTo(store.domainMigrationId),
        eqTo(CantonTimestamp.MaxValue),
        eqTo(false),
      )(any[TraceContext])
    ).thenReturn(
      Future.successful(
        Some(
          AcsSnapshot(
            snapshotRecordTime = daysAfter(30),
            migrationId = store.domainMigrationId,
            historyId = store.historyId,
            createsTableName = "creates",
            stakeholdersTableName = "stakeholders",
            unlockedAmuletBalance = None,
            lockedAmuletBalance = None,
            indexesCreated = true,
          )
        )
      )
    )
    new PruneUpdateHistoryTrigger(
      store,
      bulkStorage,
      readiness,
      acsSnapshotStore,
      dsoRulesStore,
      votesStore,
      TriggerContext(
        AutomationConfig(),
        clock,
        clock,
        TriggerEnabledSynchronization.Noop,
        RetryProvider(loggerFactory, timeouts, FutureSupervisor.Noop, NoOpMetricsFactory),
        loggerFactory,
        NoOpMetricsFactory,
      ),
    )
  }

  "PruneUpdateHistoryTrigger" should {

    "drop no partitions while the update history is loaded from bulk storage" in {
      // With a window of one day, it starts after day 0 once day 2 is ingested
      val store = mkStore(analyzableTimeWindowDuration = NonNegativeDuration.tryFromDuration(1.day))
      val beingLoaded = new AtomicBoolean(true)
      val readiness = new FakeHistoryReadiness(
        start = Some(HistoryStart.From(daysAfter(0))),
        updateHistoryBeingLoaded = beingLoaded.get(),
      )
      val trigger = mkTrigger(store, readiness)
      withoutLegacyTables {
        for {
          _ <- initStore(store, timeStart = CantonTimestamp.Epoch, partitionRunwayDays = 3)
          _ <- create(domain1, cid1, offset1, party1, store, daysAfter(0).plusSeconds(10))
          _ <- create(domain1, cid2, offset2, party1, store, daysAfter(2).plusSeconds(10))
          daysBefore <- store.listDatesWithAnyPartition()
          workDoneWhileLoading <- trigger.performWorkIfAvailable()
          daysWhileLoading <- store.listDatesWithAnyPartition()
          _ = beingLoaded.set(false)
          workDoneOnceLoaded <- trigger.performWorkIfAvailable()
          daysOnceLoaded <- store.listDatesWithAnyPartition()
        } yield {
          workDoneWhileLoading shouldBe false
          daysWhileLoading shouldBe daysBefore
          workDoneOnceLoaded shouldBe true
          daysOnceLoaded.size shouldBe daysBefore.size - 1
          daysOnceLoaded should contain(day0.plusDays(2))
        }
      }
    }

    "drop no partitions until the DsoRules and votes stores are backfilled" in {
      val store = mkStore(analyzableTimeWindowDuration = NonNegativeDuration.tryFromDuration(1.day))
      val dsoRulesBackfilled = new AtomicBoolean(false)
      val votesBackfilled = new AtomicBoolean(false)
      val trigger = mkTrigger(
        store,
        new FakeHistoryReadiness(start = Some(HistoryStart.From(daysAfter(0)))),
        dsoRulesBackfilled = dsoRulesBackfilled.get(),
        votesBackfilled = votesBackfilled.get(),
      )
      withoutLegacyTables {
        for {
          _ <- initStore(store, timeStart = CantonTimestamp.Epoch, partitionRunwayDays = 3)
          _ <- create(domain1, cid1, offset1, party1, store, daysAfter(0).plusSeconds(10))
          _ <- create(domain1, cid2, offset2, party1, store, daysAfter(2).plusSeconds(10))
          daysBefore <- store.listDatesWithAnyPartition()
          workDoneWithNeither <- trigger.performWorkIfAvailable()
          _ = votesBackfilled.set(true)
          workDoneWithVotesOnly <- trigger.performWorkIfAvailable()
          _ = votesBackfilled.set(false)
          _ = dsoRulesBackfilled.set(true)
          workDoneWithDsoRulesOnly <- trigger.performWorkIfAvailable()
          daysWhileBackfilling <- store.listDatesWithAnyPartition()
          _ = votesBackfilled.set(true)
          workDoneWithBoth <- trigger.performWorkIfAvailable()
          daysOnceBackfilled <- store.listDatesWithAnyPartition()
        } yield {
          workDoneWithNeither shouldBe false
          workDoneWithVotesOnly shouldBe false
          workDoneWithDsoRulesOnly shouldBe false
          daysWhileBackfilling shouldBe daysBefore
          workDoneWithBoth shouldBe true
          daysOnceBackfilled.size shouldBe daysBefore.size - 1
        }
      }
    }

    "drop partitions after a load turned off before it completed" in {
      val store = mkStore(analyzableTimeWindowDuration = NonNegativeDuration.tryFromDuration(1.day))
      val readiness = new FakeHistoryReadiness(
        start = Some(HistoryStart.From(daysAfter(0))),
        updateHistoryLoadComplete = false,
        updateHistoryBeingLoaded = false,
      )
      val trigger = mkTrigger(store, readiness)
      withoutLegacyTables {
        for {
          _ <- initStore(store, timeStart = CantonTimestamp.Epoch, partitionRunwayDays = 3)
          _ <- create(domain1, cid1, offset1, party1, store, daysAfter(0).plusSeconds(10))
          _ <- create(domain1, cid2, offset2, party1, store, daysAfter(2).plusSeconds(10))
          daysBefore <- store.listDatesWithAnyPartition()
          workDone <- trigger.performWorkIfAvailable()
          daysAfterPruning <- store.listDatesWithAnyPartition()
        } yield {
          workDone shouldBe true
          daysAfterPruning.size shouldBe daysBefore.size - 1
        }
      }
    }
  }
}
