// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.automation

import com.daml.metrics.api.MetricHandle.Gauge
import com.daml.metrics.api.noop.NoOpMetricsFactory
import com.digitalasset.canton.concurrent.FutureSupervisor
import com.digitalasset.canton.config.{NonNegativeDuration, NonNegativeFiniteDuration}
import com.digitalasset.canton.config.RequireTypes.PositiveInt
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.tracing.TraceContext
import com.digitalasset.canton.util.MonadUtil
import com.github.luben.zstd.ZstdOutputStream
import io.circe.syntax.*
import org.apache.pekko.NotUsed
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.util.ByteString
import org.lfdecentralizedtrust.splice.automation.{TriggerContext, TriggerEnabledSynchronization}
import org.lfdecentralizedtrust.splice.config.AutomationConfig
import org.lfdecentralizedtrust.splice.environment.RetryProvider
import org.lfdecentralizedtrust.splice.scan.admin.http.ScanHttpEncodings
import org.lfdecentralizedtrust.splice.scan.config.{AnalyzableTimeWindowConfig, ScanStorageConfig}
import org.lfdecentralizedtrust.splice.scan.config.ScanStorageConfigs.scanStorageConfigV1
import org.lfdecentralizedtrust.splice.scan.store.{
  AcsSnapshotStore,
  ScanKeyValueProvider,
  ScanKeyValueStore,
}
import org.lfdecentralizedtrust.splice.scan.store.AcsSnapshotStore.IncrementalAcsSnapshotTable
import org.lfdecentralizedtrust.splice.scan.store.bulk.{
  AcsSnapshotBulkStoragePersistentProgress,
  AcsSnapshotSeed,
  BulkStorageReader,
  UpdateHistoryBulkStoragePersistentProgress,
}
import org.lfdecentralizedtrust.splice.scan.store.bulk.backfilling.BackfillingProgress
import org.lfdecentralizedtrust.splice.scan.store.historystart.{
  FakeHistoryReadiness,
  HistoryReadiness,
  HistoryStart,
}
import org.lfdecentralizedtrust.splice.store.{
  HasS3Mock,
  HistoryMetrics,
  S3BucketConnectionForTests,
  StoreTestBase,
  UpdateHistory,
}
import org.lfdecentralizedtrust.splice.store.db.AcsSnapshotStoreTestHelpers

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.concurrent.TrieMap
import scala.concurrent.{ExecutionContext, Future}
import scala.concurrent.duration.*

class AcsSnapshotSeedTriggerStoreTest
    extends StoreTestBase
    with HasS3Mock
    with AcsSnapshotStoreTestHelpers {

  override val nextTable: IncrementalAcsSnapshotTable = IncrementalAcsSnapshotTable.NextV2

  override val initialBuckets: Seq[String] = Seq("committed")

  private val migrationId = 1L

  private val storageConfig =
    scanStorageConfigV1.copy(dbAcsSnapshotPeriodHours = 1, bulkAcsSnapshotPeriodHours = 4)

  private def minutes(m: Long) = CantonTimestamp.Epoch.plus(Duration.ofMinutes(m))

  private def hours(h: Long) = minutes(h * 60)

  private val seedTime = hours(4)

  private val joinerHistoryStart = HistoryStart.From(hours(6))

  private val imported = Seq(
    openMiningRound(dsoParty, 0L, 1.0),
    openMiningRound(dsoParty, 1L, 1.0),
    openMiningRound(dsoParty, 2L, 1.0),
  )
  private val c1 = openMiningRound(dsoParty, 3L, 1.0)
  private val c2 = openMiningRound(dsoParty, 4L, 1.0)
  private val c3 = openMiningRound(dsoParty, 5L, 1.0)

  private def ingestEarlierMigration(participantId: String): Future[Unit] =
    for {
      history <- mkUpdateHistory(migrationId = migrationId - 1, participantId = participantId)
      _ <- MonadUtil.sequentialTraverse_(imported.zipWithIndex) { case (contract, index) =>
        ingestCreate(history, contract, minutes(5L * (index + 1)))
      }
    } yield ()

  private def ingestUpdates(history: UpdateHistory): Future[Unit] =
    for {
      _ <- ingestCreate(history, c1, minutes(30))
      _ <- ingestArchive(history, imported(1), minutes(150))
      _ <- ingestCreate(history, c2, hours(5))
      _ <- ingestArchive(history, c1, hours(9))
      _ <- ingestCreate(history, c3, hours(12))
    } yield ()

  private def triggerContext = TriggerContext(
    AutomationConfig(acsSnapshotTriggerPollingInterval =
      Some(NonNegativeFiniteDuration.tryFromDuration(1.hour))
    ),
    clock,
    clock,
    TriggerEnabledSynchronization.Noop,
    RetryProvider(loggerFactory, timeouts, FutureSupervisor.Noop, NoOpMetricsFactory),
    loggerFactory,
    NoOpMetricsFactory,
  )

  private def runUntilIdle(work: () => Future[Boolean]): Future[Unit] =
    work().flatMap(worked => if (worked) runUntilIdle(work) else Future.unit)

  private def snapshotTrigger(
      store: AcsSnapshotStore,
      history: UpdateHistory,
      readiness: HistoryReadiness,
  ) = new AcsSnapshotTrigger(
    store,
    history,
    storageConfig,
    perAcsSnapshotTablesEnabled = true,
    readiness,
    triggerContext,
  )

  private def snapshotTimes(store: AcsSnapshotStore): Future[Seq[CantonTimestamp]] =
    store
      .lookupSnapshotsBefore(CantonTimestamp.MaxValue)
      .map(_.filter(_.migrationId == migrationId).map(_.snapshotRecordTime))

  private def contractIds(store: AcsSnapshotStore, at: CantonTimestamp): Future[Seq[String]] =
    queryAll(store, at, migrationId).map(_.createdEventsInPage.map(_.event.getContractId))

  private def contractIdsByTime(
      store: AcsSnapshotStore
  ): Future[Seq[(CantonTimestamp, Seq[String])]] =
    for {
      times <- snapshotTimes(store)
      ids <- MonadUtil.sequentialTraverse(times)(time => contractIds(store, time).map(time -> _))
    } yield ids

  private def founder(): Future[AcsSnapshotStore] =
    for {
      _ <- ingestEarlierMigration("founder")
      history <- mkUpdateHistory(migrationId = migrationId, participantId = "founder")
      store = mkStore(history, migrationId = migrationId)
      _ <- ingestAcs(history, imported)
      _ <- ingestUpdates(history)
      trigger = snapshotTrigger(
        store,
        history,
        new FakeHistoryReadiness(backfilled = true, start = Some(HistoryStart.Genesis)),
      )
      _ <- runUntilIdle(() => trigger.performWorkIfAvailable())
      indexTrigger = new AcsSnapshotIndexTrigger(store, triggerContext)
      _ <- runUntilIdle(() => indexTrigger.performWorkIfAvailable())
    } yield store

  private val encodings =
    ScanHttpEncodings.fromDamlValueEncoding(
      ScanStorageConfig.Encoding.ProtobufJson.damlValueEncoding
    )

  private def zstd(text: String): ByteString = {
    val out = new ByteArrayOutputStream()
    val compressing = new ZstdOutputStream(out)
    compressing.write(text.getBytes(StandardCharsets.UTF_8))
    compressing.close()
    ByteString(out.toByteArray)
  }

  private class CommittedBucket(failingKey: Option[String])
      extends S3BucketConnectionForTests(s3ConfigMock("committed"), loggerFactory) {
    val reads: TrieMap[String, Int] = TrieMap.empty
    private val failuresLeft = new AtomicInteger(1)

    override def readObject(
        key: String
    )(implicit ec: ExecutionContext): Future[Source[ByteString, NotUsed]] = {
      reads.updateWith(key)(count => Some(count.getOrElse(0) + 1))
      if (failingKey.contains(key) && failuresLeft.getAndDecrement() > 0)
        Future.failed(new IllegalStateException(s"Reading $key failed"))
      else super.readObject(key)
    }

    def put(key: String, bytes: ByteString): Future[Unit] = {
      val writer = newAppendWriteObject(key)
      val part = bytes.asByteBuffer
      writer.prepareUploadNext(part)
      writer.upload(1, part).flatMap(_ => writer.finish())
    }
  }

  private def objectKey(at: CantonTimestamp, index: Int) =
    s"${storageConfig.getSegmentFolder(at, None)}/${ScanStorageConfig.Encoding.ProtobufJson
        .storageKey("ACS", index)}"

  private def commitBulkSnapshot(
      founder: AcsSnapshotStore,
      bucket: CommittedBucket,
      at: CantonTimestamp,
  ): Future[Seq[String]] =
    for {
      events <- queryAll(founder, at, migrationId).map(_.createdEventsInPage)
      keys <- MonadUtil.sequentialTraverse(events.zipWithIndex) { case (event, index) =>
        val line = encodings
          .javaToHttpActiveContract(event.eventId, event.recordTime, event.event)
          .asJson
          .noSpacesSortKeys
        val key = objectKey(at, index)
        bucket.put(key, zstd(line + "\n")).map(_ => key)
      }
    } yield keys

  private def joinerReadiness(progress: AcsSnapshotSeed.Progress): HistoryReadiness =
    new HistoryReadiness {
      override def isHistoryBackfilled(migrationId: Long)(implicit
          tc: TraceContext
      ): Future[Boolean] = Future.successful(false)

      override def historyStart()(implicit tc: TraceContext): Future[Option[HistoryStart]] =
        Future.successful(Some(joinerHistoryStart))

      override def isAcsSnapshotSeeded(implicit tc: TraceContext): Future[Boolean] =
        progress.isSeeded()(tc, implicitly[ExecutionContext])

      override private[scan] def isUpdateHistoryBeingLoaded(implicit
          tc: TraceContext
      ): Future[Boolean] = Future.successful(false)

      override protected[this] def isUpdateHistoryLoadComplete(implicit
          tc: TraceContext
      ): Future[Boolean] = Future.successful(true)
    }

  private val peersCopied: BackfillingProgress = {
    val progress = mock[BackfillingProgress]
    when(progress.isComplete(any[TraceContext], any[ExecutionContext]))
      .thenReturn(Future.successful(true))
    progress
  }

  private final class Joiner(
      val store: AcsSnapshotStore,
      val seedProgress: AcsSnapshotSeed.Progress,
      val seedTrigger: AcsSnapshotSeedTrigger,
      val snapshotTrigger: AcsSnapshotTrigger,
      val indexTrigger: AcsSnapshotIndexTrigger,
  )

  private def joiner(
      bucket: CommittedBucket,
      analyzableTimeWindow: NonNegativeDuration,
      loadsEarlierMigration: Boolean,
  ): Future[Joiner] =
    for {
      _ <- if (loadsEarlierMigration) ingestEarlierMigration("joiner") else Future.unit
      history <- mkUpdateHistory(
        migrationId = migrationId,
        participantId = "joiner",
        analyzableTimeWindowDuration = analyzableTimeWindow,
      )
      store = mkStore(history, migrationId = migrationId)
      _ <- ingestUpdates(history)
      kvStore <- ScanKeyValueStore(
        dsoParty,
        mkParticipantId("joiner"),
        storage.underlying,
        loggerFactory,
      )
    } yield {
      val kvProvider = new ScanKeyValueProvider(kvStore, loggerFactory)
      val metrics = HistoryMetrics(NoOpMetricsFactory, migrationId)
      def acsProgress(key: String, gauge: Gauge[CantonTimestamp]) =
        new AcsSnapshotBulkStoragePersistentProgress(
          key,
          "first_acs_snapshot",
          kvProvider,
          gauge,
          loggerFactory,
        )
      def updatesProgress(
          key: String,
          gauge: Gauge[CantonTimestamp],
      ) = new UpdateHistoryBulkStoragePersistentProgress(key, kvProvider, gauge, loggerFactory)
      val reader = new BulkStorageReader(
        acsProgress("acs_staging", metrics.BulkStorage.latestAcsSnapshotStaging),
        acsProgress("acs_committed", metrics.BulkStorage.latestAcsSnapshotCommitted),
        updatesProgress("updates_staging", metrics.BulkStorage.latestUpdatesSegmentStaging),
        updatesProgress("updates_committed", metrics.BulkStorage.latestUpdatesSegmentCommitted),
        storageConfig,
        bucket,
        bucket,
        () => Future.successful(Some(joinerHistoryStart.firstOwnSegmentStart(storageConfig))),
        loggerFactory,
      )
      val seedProgress = new AcsSnapshotSeed.Progress(kvProvider, history.historyId)
      val readiness = joinerReadiness(seedProgress)
      val seed = new AcsSnapshotSeed(
        storageConfig,
        history,
        readiness,
        peersCopied,
        reader,
        bucket,
        maxLineBytes = 1 << 20,
        insertBatchSize = PositiveInt.one,
        loggerFactory,
      )
      new Joiner(
        store,
        seedProgress,
        new AcsSnapshotSeedTrigger(store, seed, seedProgress, readiness, triggerContext),
        snapshotTrigger(store, history, readiness),
        new AcsSnapshotIndexTrigger(store, triggerContext),
      )
    }

  "AcsSnapshotSeedTrigger" should {

    "give a joiner on a migration above 0 the snapshots of its peers, also the contracts from earlier migrations, with a window that reaches genesis" in {
      // The joiner holds the migration 0 updates that created the imported contracts, but
      // AcsSnapshotTrigger never reads them for migration 1: it builds migration 1's snapshots
      // from migration 1's updates only, starting from its import updates, which bulk storage
      // does not have.
      val bucket = new CommittedBucket(failingKey = None)
      for {
        founder <- founder()
        _ <- commitBulkSnapshot(founder, bucket, seedTime)
        founderContracts <- contractIdsByTime(founder)
        joiner <- joiner(
          bucket,
          analyzableTimeWindow = AnalyzableTimeWindowConfig.UnlimitedAtw,
          loadsEarlierMigration = true,
        )
        _ <- runUntilIdle(() => joiner.seedTrigger.performWorkIfAvailable())
        _ <- runUntilIdle(() => joiner.snapshotTrigger.performWorkIfAvailable())
        _ <- runUntilIdle(() => joiner.indexTrigger.performWorkIfAvailable())
        joinerContracts <- contractIdsByTime(joiner.store)
      } yield {
        founderContracts.toMap.apply(seedTime) should contain(imported(0).contractId.contractId)
        joinerContracts should not be empty
        joinerContracts.map(_._1).lastOption shouldBe founderContracts.map(_._1).lastOption
        forAll(joinerContracts) { case (time, ids) =>
          ids should contain theSameElementsAs founderContracts.toMap.apply(time)
        }
      }
    }

    "seed a joiner from the bulk ACS snapshot in the bucket, resume after a failure, and give it the snapshots of its peers" in {
      val failingKey = objectKey(seedTime, 1)
      val bucket = new CommittedBucket(failingKey = Some(failingKey))
      for {
        founder <- founder()
        keys <- commitBulkSnapshot(founder, bucket, seedTime)
        founderContracts <- contractIdsByTime(founder)
        joiner <- joiner(
          bucket,
          analyzableTimeWindow = NonNegativeDuration.tryFromDuration(7.hours),
          loadsEarlierMigration = false,
        )
        _ <- loggerFactory.suppressWarningsAndErrors(
          joiner.seedTrigger.performWorkIfAvailable()
        )
        insertedBeforeTheFailure <- joiner.seedProgress.objectsInserted(seedTime)
        seededAfterTheFailure <- joiner.seedProgress.isSeeded()
        _ <- runUntilIdle(() => joiner.seedTrigger.performWorkIfAvailable())
        seeded <- joiner.seedProgress.isSeeded()
        _ <- runUntilIdle(() => joiner.snapshotTrigger.performWorkIfAvailable())
        _ <- runUntilIdle(() => joiner.indexTrigger.performWorkIfAvailable())
        joinerContracts <- contractIdsByTime(joiner.store)
      } yield {
        keys should have size 3
        insertedBeforeTheFailure shouldBe 1
        seededAfterTheFailure shouldBe false
        seeded shouldBe true
        bucket.reads.get(keys(0)) shouldBe Some(1)
        bucket.reads.get(failingKey) shouldBe Some(2)
        founderContracts.toMap.apply(seedTime) should contain(imported(0).contractId.contractId)
        joinerContracts.map(_._1) shouldBe founderContracts.map(_._1).filter(_ >= seedTime)
        forAll(joinerContracts) { case (time, ids) =>
          ids should contain theSameElementsAs founderContracts.toMap.apply(time)
        }
      }
    }
  }
}
