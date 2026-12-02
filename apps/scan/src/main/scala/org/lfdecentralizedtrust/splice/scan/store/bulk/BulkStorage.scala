// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.store.bulk

import com.daml.metrics.api.MetricHandle.{Counter, Gauge, LabeledMetricsFactory}
import com.daml.metrics.api.MetricQualification.Traffic
import com.daml.metrics.api.{MetricInfo, MetricName, MetricsContext}
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.lifecycle.{
  AsyncOrSyncCloseable,
  FlagCloseableAsync,
  LifeCycle,
  SyncCloseable,
}
import com.digitalasset.canton.logging.{NamedLoggerFactory, NamedLogging}
import com.digitalasset.canton.time.Clock
import com.digitalasset.canton.tracing.TraceContext
import com.digitalasset.canton.util.MonadUtil
import io.grpc.Status
import io.opentelemetry.api.trace.Tracer
import org.apache.pekko.actor.ActorSystem
import org.lfdecentralizedtrust.splice.config.{AutomationConfig, S3Config, UpgradesConfig}
import org.lfdecentralizedtrust.splice.environment.{
  RetryProvider,
  SpliceLedgerClient,
  SpliceMetrics,
}
import org.lfdecentralizedtrust.splice.scan.config.{BulkStorageConfig, ScanStorageConfig}
import org.lfdecentralizedtrust.splice.scan.store.{
  AcsSnapshotStore,
  ScanKeyValueProvider,
  ScanStore,
}
import org.lfdecentralizedtrust.splice.store.{S3BucketConnection, UpdateHistory}

import scala.concurrent.{ExecutionContextExecutor, Future}
import com.digitalasset.canton.discard.Implicits.DiscardOps
import cats.implicits.*
import org.lfdecentralizedtrust.splice.PekkoRetryableService
import org.lfdecentralizedtrust.splice.http.HttpClient
import org.lfdecentralizedtrust.splice.scan.store.bulk.BulkStorage.{
  acsCommittedKvStoreKey,
  acsStagingKvStoreKey,
  firstAcsSnapshotTimestampKvStoreKey,
  legacyKvStoreKeys,
  updatesCommittedKvStoreKey,
  updatesStagingKvStoreKey,
}
import org.lfdecentralizedtrust.splice.scan.util.PeerBftScanConnection
import org.lfdecentralizedtrust.splice.scan.store.bulk.backfilling.{
  BftBulkObjectListing,
  BulkStorageBackfilling,
  KvBackfillingProgress,
  ScanPeerObjectSource,
  VerifiedObjectCopier,
}
import org.lfdecentralizedtrust.splice.scan.store.historystart.{HistoryReadiness, ScanHistoryStart}
import org.lfdecentralizedtrust.splice.util.TemplateJsonDecoder

class BulkStorage(
    storageConfig: ScanStorageConfig,
    appConfig: BulkStorageConfig,
    stagingS3Config: S3Config,
    committedS3Config: S3Config,
    acsSnapshotStore: AcsSnapshotStore,
    updateHistory: UpdateHistory,
    currentMigrationId: Long,
    kvProvider: ScanKeyValueProvider,
    historyStart: ScanHistoryStart,
    historyReadiness: HistoryReadiness,
    metricsFactory: LabeledMetricsFactory,
    automationConfig: AutomationConfig,
    backoffClock: Clock,
    store: ScanStore,
    svName: String,
    ledgerClient: SpliceLedgerClient,
    upgradesConfig: UpgradesConfig,
    override val retryProvider: RetryProvider,
    override val loggerFactory: NamedLoggerFactory,
)(implicit
    actorSystem: ActorSystem,
    tc: TraceContext,
    ec: ExecutionContextExecutor,
    tracer: Tracer,
    httpClient: HttpClient,
    templateJsonDecoder: TemplateJsonDecoder,
) extends NamedLogging
    with FlagCloseableAsync
    with RetryProvider.Has {

  val stagingConnection = S3BucketConnection(stagingS3Config, loggerFactory)
  val committedConnection = S3BucketConnection(committedS3Config, loggerFactory)
  val bulkStorageMetrics = new BulkStorage.BulkStorageMetrics(metricsFactory)(
    MetricsContext("current_migration_id" -> currentMigrationId.toString)
  )
  val scanConnection = new PeerBftScanConnection(
    store,
    svName,
    ledgerClient,
    automationConfig,
    upgradesConfig,
    backoffClock,
    retryProvider,
    loggerFactory,
  )

  val acsStagingProgress = new AcsSnapshotBulkStoragePersistentProgress(
    acsStagingKvStoreKey,
    firstAcsSnapshotTimestampKvStoreKey,
    kvProvider,
    bulkStorageMetrics.latestAcsSnapshotStaging,
    loggerFactory,
  )
  val acsCommittedProgress = new AcsSnapshotBulkStoragePersistentProgress(
    acsCommittedKvStoreKey,
    firstAcsSnapshotTimestampKvStoreKey,
    kvProvider,
    bulkStorageMetrics.latestAcsSnapshotCommitted,
    loggerFactory,
  )
  private val updatesStagingProgress = new UpdateHistoryBulkStoragePersistentProgress(
    updatesStagingKvStoreKey,
    kvProvider,
    bulkStorageMetrics.latestUpdatesSegmentStaging,
    loggerFactory,
  )
  private val updatesCommittedProgress = new UpdateHistoryBulkStoragePersistentProgress(
    updatesCommittedKvStoreKey,
    kvProvider,
    bulkStorageMetrics.latestUpdatesSegmentCommitted,
    loggerFactory,
  )

  lazy val backfillingProgress = new KvBackfillingProgress(
    updatesStagingProgress,
    acsStagingProgress,
    kvProvider,
    loggerFactory,
  )

  private val writersGate = new BulkStorageWritersGate(
    readiness = historyReadiness,
    currentMigrationId = currentMigrationId,
    peerBackfillingEnabled = appConfig.backfilling.enabled,
    peerBackfillingProgress = backfillingProgress,
    pollingInterval = appConfig.updatesPollingInterval.underlying,
    loggerFactory = loggerFactory,
  )
  val backfilling: Option[BulkStorageBackfilling] =
    Option.when(appConfig.backfilling.enabled) {
      new BulkStorageBackfilling(
        appConfig.backfilling,
        storageConfig,
        new BftBulkObjectListing(scanConnection, loggerFactory),
        new VerifiedObjectCopier(
          new ScanPeerObjectSource(scanConnection),
          VerifiedObjectCopier.randomPeer,
          stagingConnection,
          committedConnection,
          appConfig.backfilling.downloadParallelism,
          loggerFactory,
        ),
        backfillingProgress,
        new BulkStorageBackfilling.UpToFirstOwnSegment(historyStart, storageConfig),
        loggerFactory,
      )
    }

  val reader = new BulkStorageReader(
    acsStagingProgress,
    acsCommittedProgress,
    updatesStagingProgress,
    updatesCommittedProgress,
    storageConfig,
    stagingConnection,
    committedConnection,
    () => historyStart.get.map(_.map(_.firstOwnSegmentStart(storageConfig))),
    loggerFactory,
  )

  val acsStagingWriter = new AcsSnapshotBulkStorageWriterFromDb(
    storageConfig,
    appConfig,
    acsSnapshotStore,
    updateHistory,
    stagingConnection,
    bulkStorageMetrics,
    loggerFactory,
  )
  val acsStaging = new AcsSnapshotBulkStorage(
    "AcsSnapshotBulkStorageStaging",
    acsStagingWriter,
    acsStagingProgress,
    appConfig,
    writersGate.whenSnapshotsMayStart("AcsSnapshotBulkStorageStaging"),
    loggerFactory,
  )
  val acsCommittedWriter = new AcsSnapshotBulkStorageCommitFromStaging(
    stagingConnection,
    committedConnection,
    reader,
    appConfig,
    scanConnection,
    objs =>
      objs.foreach { obj =>
        val encoding = ScanStorageConfig.Encoding.all.toList
          .collectFirst {
            case enc if enc.storageKeyRegex("ACS").matches(obj.key) =>
              enc.key
          }
          .getOrElse("unknown")
        bulkStorageMetrics.incAcsSnapshotObjects(encoding, "committed")
      },
    loggerFactory,
  )
  val acsCommitted = new AcsSnapshotBulkStorage(
    "AcsSnapshotBulkStorageCommitted",
    acsCommittedWriter,
    acsCommittedProgress,
    appConfig,
    writersGate.whenUpdatesMayStart("AcsSnapshotBulkStorageCommitted"),
    loggerFactory,
  )
  val updatesStagingWriter = new UpdateHistoryBulkStorageWriterFromDb(
    storageConfig,
    appConfig,
    updateHistory,
    stagingConnection,
    bulkStorageMetrics,
    loggerFactory,
  )
  val updatesStaging = new UpdateHistoryBulkStorage(
    "UpdateHistoryBulkStorageStaging",
    updatesStagingWriter,
    updatesStagingProgress,
    appConfig,
    writersGate.whenUpdatesMayStart("UpdateHistoryBulkStorageStaging"),
    loggerFactory,
  )
  val updatesCommittedWriter = new UpdateHistoryBulkStorageCommitFromStaging(
    stagingConnection,
    committedConnection,
    reader,
    appConfig,
    scanConnection,
    objs =>
      objs.foreach { obj =>
        val encoding = ScanStorageConfig.Encoding.all.toList
          .collectFirst {
            case enc if enc.storageKeyRegex("updates").matches(obj.key) =>
              enc.key
          }
          .getOrElse("unknown")
        bulkStorageMetrics.incUpdateObjects(encoding, "committed")
      },
    loggerFactory,
  )
  val updatesCommitted = new UpdateHistoryBulkStorage(
    "UpdateHistoryBulkStorageCommitted",
    updatesCommittedWriter,
    updatesCommittedProgress,
    appConfig,
    writersGate.whenUpdatesMayStart("UpdateHistoryBulkStorageCommitted"),
    loggerFactory,
  )

  // Services are only started once initialization has completed.
  private lazy val services =
    (backfilling.toList ++ Seq[PekkoRetryableService[?]](
      acsStaging,
      acsCommitted,
      updatesStaging,
      updatesCommitted,
    )).map(_.asPekkoRetryingService(automationConfig, backoffClock, retryProvider))

  private def initialize(): Future[BulkStorage] = {
    val resetAll =
      if (appConfig.debugForceStartFromGenesis) {
        logger.warn(
          "debugForceStartFromGenesis is set to true, resetting all bulk storage progress and starting from genesis"
        )
        for {
          _ <- acsStagingProgress.reset
          _ <- acsCommittedProgress.reset
          _ <- updatesStagingProgress.reset
          _ <- updatesCommittedProgress.reset
          _ <- backfillingProgress.resetCompletion()
          _ <- deleteLegacyKeys()
        } yield ()
      } else Future.unit
    resetAll.map { _ =>
      services.discard
      this
    }
  }

  // TODO(#7745): remove deleteLegacyKeys and legacyKvStoreKeys once this is deployed on DevNet
  private def deleteLegacyKeys(): Future[Unit] =
    MonadUtil.sequentialTraverse_(legacyKvStoreKeys)(kvProvider.store.deleteKey(_))

  final override def closeAsync(): Seq[AsyncOrSyncCloseable] =
    services.flatMap(_.closeAsync()) :+
      SyncCloseable("peer scan connection", LifeCycle.close(scanConnection)(logger)) :+
      SyncCloseable("bulk storage metrics", bulkStorageMetrics.close())
}

object BulkStorage {

  class BulkStorageMetrics(metricsFactory: LabeledMetricsFactory)(implicit
      metricsContext: MetricsContext
  ) extends AutoCloseable {
    private val prefix: MetricName = SpliceMetrics.MetricsPrefix :+ "history" :+ "bulk-storage"

    val latestUpdatesSegmentStaging: Gauge[CantonTimestamp] =
      SpliceMetrics.cantonTimestampGauge(
        metricsFactory,
        MetricInfo(
          name = prefix :+ "latest-updates-segment-staging",
          summary =
            "The end timestamp of the latest segment for which all updates have been dumped to the staging bucket of bulk storage",
          Traffic,
        ),
        initial = CantonTimestamp.MinValue,
      )(metricsContext)

    val latestUpdatesSegmentCommitted: Gauge[CantonTimestamp] =
      SpliceMetrics.cantonTimestampGauge(
        metricsFactory,
        MetricInfo(
          name = prefix :+ "latest-updates-segment-committed",
          summary =
            "The end timestamp of the latest segment for which all updates have been dumped to the committed bucket of bulk storage",
          Traffic,
        ),
        initial = CantonTimestamp.MinValue,
      )(metricsContext)

    val latestAcsSnapshotStaging: Gauge[CantonTimestamp] =
      SpliceMetrics.cantonTimestampGauge(
        metricsFactory,
        MetricInfo(
          name = prefix :+ "latest-acs-snapshot-staging",
          summary =
            "The timestamp of the latest ACS snapshot which has been fully dumped to the staging bucket of bulk storage",
          Traffic,
        ),
        initial = CantonTimestamp.MinValue,
      )(metricsContext)

    val latestAcsSnapshotCommitted: Gauge[CantonTimestamp] =
      SpliceMetrics.cantonTimestampGauge(
        metricsFactory,
        MetricInfo(
          name = prefix :+ "latest-acs-snapshot-committed",
          summary =
            "The timestamp of the latest ACS snapshot which has been fully dumped to the committed bucket of bulk storage",
          Traffic,
        ),
        initial = CantonTimestamp.MinValue,
      )(metricsContext)

    val objectsCount: Counter =
      metricsFactory.counter(
        MetricInfo(
          name = prefix :+ "object-count",
          summary = "The number of S3 objects created",
          Traffic,
        )
      )(metricsContext)

    val updatesCount: Counter =
      metricsFactory.counter(
        MetricInfo(
          name = prefix :+ "updates-count",
          summary =
            "The number of updates processed for bulk storage since the last application restart",
          Traffic,
        )
      )(metricsContext)

    val contractsCount: Counter =
      metricsFactory.counter(
        MetricInfo(
          name = prefix :+ "contracts-count",
          summary =
            "The number of active contracts processed for bulk storage since the last application restart",
          Traffic,
        )
      )(metricsContext)

    def incAcsSnapshotObjects(encoding: String, bucket: String): Unit =
      objectsCount.inc()(
        MetricsContext("object_type" -> "ACS_snapshots", "encoding" -> encoding, "bucket" -> bucket)
      )

    def incUpdateObjects(encoding: String, bucket: String): Unit =
      objectsCount.inc()(
        MetricsContext("object_type" -> "updates", "encoding" -> encoding, "bucket" -> bucket)
      )

    def incUpdatesCount(count: Int): Unit =
      updatesCount.inc(count.toLong)(MetricsContext.Empty)

    def incContractsCount(count: Int): Unit =
      contractsCount.inc(count.toLong)(MetricsContext.Empty)

    override def close(): Unit = {
      latestUpdatesSegmentStaging.close()
      latestUpdatesSegmentCommitted.close()
      latestAcsSnapshotStaging.close()
      latestAcsSnapshotCommitted.close()
    }
  }

  val acsStagingKvStoreKey = "latest_acs_snapshot_in_bulk_storage_staging_v2"
  val acsCommittedKvStoreKey = "latest_acs_snapshot_in_bulk_storage_committed_v2"
  val updatesStagingKvStoreKey = "latest_updates_segment_in_bulk_storage_staging_v2"
  val updatesCommittedKvStoreKey = "latest_updates_segment_in_bulk_storage_committed_v2"
  val firstAcsSnapshotTimestampKvStoreKey = "first_acs_snapshot_timestamp_in_bulk_storage_v2"

  val legacyKvStoreKeys: Seq[String] = Seq(
    "latest_acs_snapshot_in_bulk_storage_staging",
    "latest_acs_snapshot_in_bulk_storage_committed",
    "latest_updates_segment_in_bulk_storage_staging",
    "latest_updates_segment_in_bulk_storage_committed",
    "first_acs_snapshot_timestamp_in_bulk_storage",
    "bulk_storage_backfill_complete",
  )

  def apply(
      storageConfig: ScanStorageConfig,
      appConfig: BulkStorageConfig,
      acsSnapshotStore: AcsSnapshotStore,
      updateHistory: UpdateHistory,
      currentMigrationId: Long,
      kvProvider: ScanKeyValueProvider,
      historyStart: ScanHistoryStart,
      historyReadiness: HistoryReadiness,
      metricsFactory: LabeledMetricsFactory,
      automationConfig: AutomationConfig,
      backoffClock: Clock,
      store: ScanStore,
      svName: String,
      ledgerClient: SpliceLedgerClient,
      upgradesConfig: UpgradesConfig,
      retryProvider: RetryProvider,
      loggerFactory: NamedLoggerFactory,
  )(implicit
      actorSystem: ActorSystem,
      tc: TraceContext,
      ec: ExecutionContextExecutor,
      tracer: Tracer,
      httpClient: HttpClient,
      templateJsonDecoder: TemplateJsonDecoder,
  ): Future[BulkStorage] = {
    val logger = loggerFactory.getTracedLogger(classOf[BulkStorage])

    (appConfig.staging, appConfig.committed).tupled.fold {
      logger.debug("s3 connection not configured, not dumping to bulk storage")(tc)
      throw Status.FAILED_PRECONDITION
        .withDescription("S3 connection not configured, cannot initialize bulk storage")
        .asRuntimeException()
    } { case (stagingS3Config, committedS3Config) =>
      new BulkStorage(
        storageConfig,
        appConfig,
        stagingS3Config,
        committedS3Config,
        acsSnapshotStore,
        updateHistory,
        currentMigrationId,
        kvProvider,
        historyStart,
        historyReadiness,
        metricsFactory,
        automationConfig,
        backoffClock,
        store,
        svName,
        ledgerClient,
        upgradesConfig,
        retryProvider,
        loggerFactory,
      ).initialize()
    }
  }
}
