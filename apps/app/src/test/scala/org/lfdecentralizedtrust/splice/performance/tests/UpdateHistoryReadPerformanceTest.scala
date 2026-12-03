package org.lfdecentralizedtrust.splice.performance.tests

import org.lfdecentralizedtrust.splice.scan.store.ScanKeyValueStore
import com.digitalasset.canton.time.WallClock

import com.daml.metrics.api.MetricsContext
import com.daml.metrics.api.noop.NoOpMetricsFactory
import com.digitalasset.canton.config.CantonRequireTypes.InstanceName
import com.digitalasset.canton.config.{
  NonNegativeFiniteDuration,
  ProcessingTimeout,
  QueryCostMonitoringConfig,
  StorageConfig,
}
import com.digitalasset.canton.logging.{ErrorLoggingContext, NamedLoggerFactory}
import com.digitalasset.canton.resource.DbStorage
import com.digitalasset.canton.topology.PartyId
import com.digitalasset.canton.tracing.TraceContext
import com.typesafe.config.Config
import org.apache.pekko.actor.ActorSystem
import org.lfdecentralizedtrust.splice.config.{IngestionConfig, SpliceConfig}
import io.circe.syntax.*
import org.lfdecentralizedtrust.splice.http.v0.definitions.{DamlValueEncoding, UpdateHistoryItem}
import org.lfdecentralizedtrust.splice.scan.admin.http.ScanJsonSupport.*
import org.lfdecentralizedtrust.splice.scan.admin.http.{
  ExternalHashInclusionPolicy,
  ScanHttpEncodings,
}
import org.lfdecentralizedtrust.splice.scan.config.{
  AnalyzableTimeWindowConfig,
  ScanAppBackendConfig,
}
import org.lfdecentralizedtrust.splice.store.db.AcsJdbcTypes.StoreMemberId
import org.lfdecentralizedtrust.splice.store.db.InternedStringStore
import org.lfdecentralizedtrust.splice.store.{TreeUpdateWithMigrationId, UpdateHistory}
import pureconfig.ConfigReader
import pureconfig.generic.semiauto.deriveReader

import java.nio.file.Path
import scala.concurrent.duration.FiniteDuration
import scala.concurrent.{ExecutionContext, Future}

/** Read performance test for UpdateHistory.
  *
  * Ingests tx updates from a JSON dump into UpdateHistory, then benchmarks
  * reading each update back via getUpdate(updateId).
  */
class UpdateHistoryReadPerformanceTest(
    dsoParty: PartyId,
    migrationId: Long,
    updateHistoryDumpPath: Path,
    storageConfig: StorageConfig,
    timeouts: ProcessingTimeout,
    loggerFactory: NamedLoggerFactory,
    ingestionConfig: IngestionConfig = IngestionConfig(),
)(implicit ec: ExecutionContext, actorSystem: ActorSystem)
    extends StoreReadPerformanceTest(
      updateHistoryDumpPath,
      storageConfig,
      timeouts,
      loggerFactory,
      ingestionConfig,
    ) {

  override type Store = UpdateHistory

  override protected def logQueryCost: Option[QueryCostMonitoringConfig] =
    Some(QueryCostMonitoringConfig(every = NonNegativeFiniteDuration.ofSeconds(5)))

  override protected def mkStore(storage: DbStorage): Future[UpdateHistory] = {
    implicit val initTc: TraceContext = TraceContext.empty
    implicit val elc: ErrorLoggingContext = ErrorLoggingContext.fromTracedLogger(logger)
    for {
      kvStore <- ScanKeyValueStore(
        dsoParty,
        mkParticipantId(this.getClass.getSimpleName),
        storage,
        loggerFactory,
      )
      updateHistory <- UpdateHistory.create(
        storage = storage,
        domainMigrationId = migrationId,
        storeName = this.getClass.getName,
        participantId = StoreMemberId(mkParticipantId(this.getClass.getSimpleName)),
        updateStreamParty = dsoParty,
        backfillingRequired = UpdateHistory.BackfillingRequirement.BackfillingNotRequired,
        internedStringStore = InternedStringStore.createWithoutWarmup(
          storage,
          10_000L,
          FiniteDuration(1, "hour"),
          loggerFactory,
          NoOpMetricsFactory,
        ),
        keyValueStore = kvStore,
        analyzableTimeWindowDuration = AnalyzableTimeWindowConfig.UnlimitedAtw,
        loggerFactory = loggerFactory,
        enableImportUpdateBackfill = false,
        metrics = new UpdateHistory.UpdateHistoryMetrics(NoOpMetricsFactory)(MetricsContext.Empty),
        new WallClock(timeouts, loggerFactory),
      )
    } yield updateHistory
  }

  override protected def readOperations(
      store: UpdateHistory,
      txs: Seq[TreeUpdateWithMigrationId],
  ): Seq[ReadOperation] =
    Seq(
      // (1) fetches the update from the DB and create LAPI API object
      getUpdateByIdOperation(store, txs),
      // (2) converts LAPI API object to Scan API object
      encodeUpdateOperation(txs),
      // (3) v1-to-v2 reshape of Scan API object
      // our preliminary benchmarks show v1-to-v2 only consumes 2% of the overall execution time, so we ignore it.
      // (4) serializes the Scan API object to JSON
      serializeJsonOperation(txs),
    )

  /** Fetches the update from the store and decode. */
  private def getUpdateByIdOperation(
      store: UpdateHistory,
      txs: Seq[TreeUpdateWithMigrationId],
  ): ReadOperation = {
    val updateIds = txs.map(_.update.update.updateId)
    ReadOperation(
      name = "getUpdate",
      execute = { implicit tc: TraceContext =>
        updateIds.foldLeft(Future.successful(())) { (accF, updateId) =>
          accF.flatMap { _ =>
            store.getUpdate(updateId).map(_ => ())
          }
        }
      },
    )
  }

  /** Runs ScanHttpEncodings.encodeUpdate. This isolates the
    * cost of the encoding step from the cost of the DB read.
    */
  private def encodeUpdateOperation(
      txs: Seq[TreeUpdateWithMigrationId]
  ): ReadOperation = {
    ReadOperation(
      name = "encodeUpdate",
      execute = { implicit tc: TraceContext =>
        implicit val elc: ErrorLoggingContext =
          ErrorLoggingContext.fromTracedLogger(logger)(tc)
        Future {
          txs.foreach { tx =>
            val _ = ScanHttpEncodings.encodeUpdate(
              tx,
              encoding = DamlValueEncoding.members.LedgerApiJson,
              version = ScanHttpEncodings.V1,
              hashInclusionPolicy = ExternalHashInclusionPolicy.ApplyThreshold,
              externalTransactionHashThresholdTime =
                ScanAppBackendConfig.DefaultExternalTransactionHashThresholdTime,
            )
          }
        }
      },
    )
  }

  /** Runs circe JSON serialization on the already-encoded API objects.
    */
  private def serializeJsonOperation(
      txs: Seq[TreeUpdateWithMigrationId]
  ): ReadOperation = {
    implicit val elc: ErrorLoggingContext =
      ErrorLoggingContext.fromTracedLogger(logger)(TraceContext.empty)
    // encode outside the timed block so only the JSON serialization is measured.
    // .toVector.map ensures the encoding is done eagerly, not lazily during the timed block.
    // encodeCount verifies this at runtime
    val encodeCount = new java.util.concurrent.atomic.AtomicInteger(0)
    val encoded: Seq[UpdateHistoryItem] = txs.toVector.map { tx =>
      encodeCount.incrementAndGet()
      ScanHttpEncodings.encodeUpdate(
        tx,
        encoding = DamlValueEncoding.members.LedgerApiJson,
        version = ScanHttpEncodings.V1,
        hashInclusionPolicy = ExternalHashInclusionPolicy.ApplyThreshold,
        externalTransactionHashThresholdTime =
          ScanAppBackendConfig.DefaultExternalTransactionHashThresholdTime,
      )
    }
    require(
      encodeCount.get() == txs.size,
      s"encode did not run eagerly at construction: expected ${txs.size}, got ${encodeCount.get()}",
    )
    ReadOperation(
      name = "serializeJson",
      execute = { (_: TraceContext) =>
        Future {
          val encodeCountBefore = encodeCount.get()
          encoded.foreach { item =>
            // mirror the HTTP layer's circe marshaller exactly
            val _ = io.circe.Printer.noSpaces.print(item.asJson)
          }
          require(
            encodeCount.get() == encodeCountBefore,
            s"encode leaked into the timed serialization block: count increased from " +
              s"$encodeCountBefore to ${encodeCount.get()}",
          )
        }
      },
    )
  }

  override protected def verifyReadResults(
      store: UpdateHistory,
      originalTxs: Seq[TreeUpdateWithMigrationId],
  )(implicit tc: TraceContext): Future[Unit] = {
    originalTxs.foldLeft(Future.successful(())) { (accF, originalTx) =>
      accF.flatMap { _ =>
        val updateId = originalTx.update.update.updateId
        store.getUpdate(updateId).map {
          case Some(readBack) =>
            if (readBack.update.update.updateId != originalTx.update.update.updateId) {
              throw new AssertionError(
                s"Update ID mismatch: expected ${originalTx.update.update.updateId}, got ${readBack.update.update.updateId}"
              )
            }
            if (readBack.migrationId != originalTx.migrationId) {
              throw new AssertionError(
                s"Migration ID mismatch for update $updateId: expected ${originalTx.migrationId}, got ${readBack.migrationId}"
              )
            }
            if (readBack.update.update.recordTime != originalTx.update.update.recordTime) {
              throw new AssertionError(
                s"Record time mismatch for update $updateId: expected ${originalTx.update.update.recordTime}, got ${readBack.update.update.recordTime}"
              )
            }
          case None =>
            throw new AssertionError(
              s"Update $updateId was ingested but not found during verification"
            )
        }
      }
    }
  }
}

object UpdateHistoryReadPerformanceTest {

  case class UpdateHistoryReadPerformanceTestConfig(
      dsoParty: String,
      migrationId: Long,
  )
  private implicit val configReader: ConfigReader[UpdateHistoryReadPerformanceTestConfig] =
    deriveReader[UpdateHistoryReadPerformanceTestConfig]

  def tryCreate(updateHistoryDumpPath: Path, config: Config, loggerFactory: NamedLoggerFactory)(
      implicit
      ec: ExecutionContext,
      actorSystem: ActorSystem,
  ): UpdateHistoryReadPerformanceTest = {
    val spliceConfig = SpliceConfig.loadOrThrow(config)
    val sv1Config = spliceConfig.scanApps.getOrElse(
      InstanceName.tryCreate("sv1Scan"),
      throw new IllegalArgumentException("SV1 config not found"),
    )

    configReader
      .from(config.getValue("performance.tests.UpdateHistoryRead"))
      .fold(
        err =>
          throw new IllegalArgumentException(
            s"Failed to read UpdateHistoryReadPerformanceTest config: $err"
          ),
        cfg =>
          new UpdateHistoryReadPerformanceTest(
            PartyId.tryFromProtoPrimitive(cfg.dsoParty),
            cfg.migrationId,
            updateHistoryDumpPath,
            sv1Config.storage,
            spliceConfig.parameters.timeouts.processing,
            loggerFactory,
            sv1Config.automation.ingestion,
          ),
      )
  }
}
