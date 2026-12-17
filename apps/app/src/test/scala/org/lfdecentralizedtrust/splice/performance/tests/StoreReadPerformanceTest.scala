package org.lfdecentralizedtrust.splice.performance.tests

import org.lfdecentralizedtrust.splice.environment.ledger.api.{
  LedgerClient,
  TreeUpdateOrOffsetCheckpoint,
}
import org.lfdecentralizedtrust.splice.store.StoreTestBase.mockLedgerConnectionWithUpdates
import com.digitalasset.canton.config.{ProcessingTimeout, StorageConfig}
import com.digitalasset.canton.logging.NamedLoggerFactory
import com.digitalasset.canton.tracing.TraceContext
import com.digitalasset.canton.util.MonadUtil
import org.apache.pekko.actor.ActorSystem
import org.lfdecentralizedtrust.splice.config.IngestionConfig
import org.lfdecentralizedtrust.splice.store.MultiDomainAcsStore.HasIngestionSink
import org.lfdecentralizedtrust.splice.store.TreeUpdateWithMigrationId

import io.circe.Json
import java.lang.management.ManagementFactory
import java.nio.file.{Files, Path}
import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.CollectionConverters.*

final case class StoreReadPerfMetrics(
    totalTimeNs: BigDecimal,
    peakHeapBytes: BigDecimal,
    cpuToWallClockRatio: BigDecimal,
    gcTimeNs: BigDecimal,
    updateSizeBytes: Long,
    numUpdates: Long,
)

final case class ReadOperation(
    name: String,
    execute: TraceContext => Future[Unit],
)

/** Base class for store read performance tests.
  *
  * This reuses the ingestion infrastructure: it loads data from a JSON dump,
  * ingests it into the store, and then benchmarks a read operation.
  */
abstract class StoreReadPerformanceTest(
    updateHistoryDumpPath: Path,
    storageConfig: StorageConfig,
    timeouts: ProcessingTimeout,
    loggerFactory: NamedLoggerFactory,
    ingestionConfig: IngestionConfig = IngestionConfig(),
)(implicit ec: ExecutionContext, actorSystem: ActorSystem)
    extends BaseStorePerformanceTest(
      updateHistoryDumpPath,
      storageConfig,
      timeouts,
      loggerFactory,
      ingestionConfig,
    ) {

  override type Store <: HasIngestionSink

  protected def readOperations(
      store: Store,
      txs: Seq[TreeUpdateWithMigrationId],
  ): Seq[ReadOperation]

  /** Verify that the data read back from the store matches the original ingested data. */
  protected def verifyReadResults(
      store: Store,
      originalTxs: Seq[TreeUpdateWithMigrationId],
  )(implicit tc: TraceContext): Future[Unit]

  @SuppressWarnings(Array("org.lfdecentralizedtrust.splice.wart.Println"))
  def run(): Future[Unit] = withStorage { storage =>
    TraceContext
      .withNewTraceContext(this.getClass.getName) { implicit tc =>
        for {
          store <- mkStore(storage)
          txs = loadTxsFromDump()
          _ <- store.ingestionSink.initialize(
            mockLedgerConnectionWithUpdates(
              txs.map(tx =>
                LedgerClient.GetTreeUpdatesResponse(
                  TreeUpdateOrOffsetCheckpoint.Update(tx.update.update, tx.update.synchronizerId)
                )
              )
            )
          )
          _ <- ingestAll(store, txs)

          /** TODO(#4790): We need to address the temporal locality here,
            * we just write and read immediately, which is not what we have in production.
            *  Need to flush the caches(db etc)
            */
          metricsByOp <- runReadBenchmarks(store, txs)
          _ <- verifyReadResults(store, txs)
          _ = metricsByOp.foreach { case (opName, m) => writeReadMetrics(opName, m) }
        } yield ()
      }
  }

  @SuppressWarnings(Array("org.lfdecentralizedtrust.splice.wart.Println"))
  private def writeReadMetrics(opName: String, metrics: StoreReadPerfMetrics): Unit = {
    val completionEpochSec = java.time.Instant.now().getEpochSecond
    val jobName = "splice_perf_read"

    def metric(metricName: String, description: String, value: BigDecimal): Json = Json.obj(
      "name" -> Json.fromString(s"${jobName}_$metricName"),
      "description" -> Json.fromString(description),
      "value" -> Json.fromBigDecimal(value),
    )

    val metricsJson = Json.arr(
      metric("total_time_ns", "Total read time in nanoseconds", metrics.totalTimeNs),
      metric(
        "avg_item_time_ns",
        "Average nanoseconds per read update (total_time_ns / num_updates)",
        if (metrics.numUpdates > 0) metrics.totalTimeNs / BigDecimal(metrics.numUpdates)
        else BigDecimal(0),
      ),
      metric(
        "completion_timestamp_seconds",
        "Epoch seconds when the test run completed",
        BigDecimal(completionEpochSec),
      ),
      metric(
        "peak_heap_bytes",
        "Peak JVM heap memory usage in bytes observed during read",
        metrics.peakHeapBytes,
      ),
      metric(
        "cpu_to_wall_clock_ratio",
        "Ratio of process CPU time to wall-clock time (>0.7=CPU-bound, 0.25~0.7=standard, <0.25=I/O-bound)",
        metrics.cpuToWallClockRatio,
      ),
      metric(
        "gc_time_ns",
        "Time the JVM garbage collectors reported during the read, in nanoseconds",
        metrics.gcTimeNs,
      ),
      metric(
        "update_size_bytes",
        "Size of the update dump file in bytes",
        BigDecimal(metrics.updateSizeBytes),
      ),
      metric(
        "num_updates",
        "Number of updates read",
        BigDecimal(metrics.numUpdates),
      ),
    )

    println(
      s"${this.getClass.getName}: Read metrics for '$opName':\n${metricsJson.spaces2}"
    )
    writeMetricsFile(metricsJson, "store-read-perf-metrics", "Read", opName = Some(opName))
  }

  private val warmUpRuns = 1
  private val measuredRuns = 5

  @SuppressWarnings(Array("org.lfdecentralizedtrust.splice.wart.Println"))
  private def runReadBenchmarks(store: Store, txs: Seq[TreeUpdateWithMigrationId])(implicit
      tc: TraceContext
  ): Future[Seq[(String, StoreReadPerfMetrics)]] = {
    val ops = readOperations(store, txs)
    val updateSizeBytes = Files.size(updateHistoryDumpPath)
    MonadUtil.sequentialTraverse(ops) { op =>
      for {
        allSamples <- MonadUtil.sequentialTraverse(1 to warmUpRuns + measuredRuns)(run =>
          measureOnce(op, run, updateSizeBytes, txs.size.toLong)
        )
        samples = allSamples.drop(warmUpRuns)
        sorted = samples.sortBy(_.totalTimeNs)
        median = sorted(sorted.size / 2)
        _ = {
          val allRuns = samples.map(s => f"${s.totalTimeNs / 1e6}%.2f").mkString(", ")
          val msg =
            f"Read '${op.name}': median time=${median.totalTimeNs / 1e6}%.2f ms of $measuredRuns runs " +
              s"after $warmUpRuns warm-up run(s), all runs [$allRuns] ms"
          logger.info(msg)
          println(s"${this.getClass.getName}: $msg")
        }
      } yield op.name -> median
    }
  }

  private def gcTimeNs: Long =
    ManagementFactory.getGarbageCollectorMXBeans.asScala
      .map(_.getCollectionTime)
      .filter(_ >= 0)
      .sum * 1000000L

  @SuppressWarnings(Array("org.lfdecentralizedtrust.splice.wart.Println"))
  private def measureOnce(
      op: ReadOperation,
      run: Int,
      updateSizeBytes: Long,
      numUpdates: Long,
  )(implicit tc: TraceContext): Future[StoreReadPerfMetrics] = {
    System.gc()
    val gcBefore = gcTimeNs
    val wallBefore = System.nanoTime()
    val cpuBefore = getProcessCpuTimeNs
    val dbSeqBefore = dbExecSeq
    op.execute(tc).map { _ =>
      val wallAfter = System.nanoTime()
      val cpuAfter = getProcessCpuTimeNs
      val gcNs = math.max(gcTimeNs - gcBefore, 0L)
      val db = dbExecWindow(dbSeqBefore)
      val wait = dbWaitWindow(dbSeqBefore)
      val duration = wallAfter - wallBefore
      val cpuDeltaNs = math.max(cpuAfter - cpuBefore, 0L)
      val dbExecNs = db.totalNanos
      val dbWaitNs = wait.totalNanos
      val heapUsed = getHeapUsedBytes
      val cpuToWallClockRatio =
        if (duration > 0) BigDecimal(cpuDeltaNs) / BigDecimal(duration) else BigDecimal(0)

      val runLabel =
        if (run <= warmUpRuns) s"$run/${warmUpRuns + measuredRuns} (warm-up)"
        else s"$run/${warmUpRuns + measuredRuns}"
      val msg =
        f"Read '${op.name}' run $runLabel: time=${BigDecimal(duration) / 1e6}%.2f ms, " +
          f"dbWait=${BigDecimal(dbWaitNs) / 1e6}%.2f ms, " +
          f"dbExec=${BigDecimal(dbExecNs) / 1e6}%.2f ms, " +
          f"nonDb=${BigDecimal(math.max(duration - dbWaitNs - dbExecNs, 0L)) / 1e6}%.2f ms, " +
          f"gc=${BigDecimal(gcNs) / 1e6}%.2f ms, " +
          f"dbQueries=${db.count}, maxDbQuery=${BigDecimal(db.maxNanos) / 1e6}%.2f ms, " +
          f"updateSize=$updateSizeBytes bytes, numUpdates=$numUpdates"
      logger.info(msg)
      println(s"${this.getClass.getName}: $msg")
      val breakdown = db.breakdown.toSeq
        .sortBy { case (_, (_, ns)) => -ns }
        .map { case (cs, (c, ns)) => f"$cs: n=$c, ${BigDecimal(ns) / 1e6}%.2f ms" }
        .mkString("; ")
      println(s"${this.getClass.getName}:   DB query breakdown [$breakdown]")

      StoreReadPerfMetrics(
        totalTimeNs = BigDecimal(duration),
        peakHeapBytes = heapUsed,
        cpuToWallClockRatio = cpuToWallClockRatio,
        gcTimeNs = BigDecimal(gcNs),
        updateSizeBytes = updateSizeBytes,
        numUpdates = numUpdates,
      )
    }
  }

}
