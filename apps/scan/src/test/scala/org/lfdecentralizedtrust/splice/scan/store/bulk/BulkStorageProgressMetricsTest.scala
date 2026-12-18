// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.store.bulk

import cats.data.OptionT
import com.daml.metrics.api.MetricsContext
import com.daml.metrics.api.testing.InMemoryMetricsFactory
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.tracing.TraceContext
import com.digitalasset.canton.{BaseTest, HasExecutionContext}
import io.circe.Decoder
import org.lfdecentralizedtrust.splice.scan.store.ScanKeyValueProvider
import org.lfdecentralizedtrust.splice.store.{HistoryMetrics, KeyValueStore}
import org.scalatest.wordspec.AnyWordSpec

import scala.concurrent.{ExecutionContext, Future}

class BulkStorageProgressMetricsTest extends AnyWordSpec with BaseTest with HasExecutionContext {

  private val stored = CantonTimestamp.ofEpochSecond(1000)
  private val ahead = CantonTimestamp.ofEpochSecond(2000)

  private def kvStoreReturning[T](key: String, value: T): KeyValueStore = {
    val kvStore = mock[KeyValueStore]
    when(
      kvStore.readValueAndLogOnDecodingFailure[T](eqTo(key))(
        any[Decoder[T]],
        any[TraceContext],
        any[ExecutionContext],
      )
    ).thenReturn(OptionT[Future, T](Future.successful(Some(value))))
    when(kvStore.deleteKey(any[String])(any[TraceContext])).thenReturn(Future.unit)
    kvStore
  }

  private def metrics = new HistoryMetrics(new InMemoryMetricsFactory)(MetricsContext.Empty)

  "UpdateHistoryBulkStoragePersistentProgress" should {
    val key = "latest_updates_segment"

    def progressWith(gauge: com.daml.metrics.api.MetricHandle.Gauge[CantonTimestamp]) =
      new UpdateHistoryBulkStoragePersistentProgress(
        key,
        new ScanKeyValueProvider(
          kvStoreReturning(key, UpdatesSegment(CantonTimestamp.Epoch, stored)),
          loggerFactory,
        ),
        gauge,
        loggerFactory,
      )

    "set the gauge from the stored segment on read" in {
      val gauge = metrics.BulkStorage.latestUpdatesSegmentStaging
      progressWith(gauge).readLatestProcessedSegment.futureValue
      gauge.getValue shouldBe stored
    }

    "not move the gauge back on read" in {
      val gauge = metrics.BulkStorage.latestUpdatesSegmentStaging
      gauge.updateValue(ahead)
      progressWith(gauge).readLatestProcessedSegment.futureValue
      gauge.getValue shouldBe ahead
    }

    "clear the gauge on reset" in {
      val gauge = metrics.BulkStorage.latestUpdatesSegmentStaging
      gauge.updateValue(ahead)
      progressWith(gauge).reset.futureValue
      gauge.getValue shouldBe CantonTimestamp.MinValue
    }
  }

  "AcsSnapshotBulkStoragePersistentProgress" should {
    val key = "latest_acs_snapshot"

    def progressWith(gauge: com.daml.metrics.api.MetricHandle.Gauge[CantonTimestamp]) =
      new AcsSnapshotBulkStoragePersistentProgress(
        key,
        "first_acs_snapshot",
        new ScanKeyValueProvider(kvStoreReturning(key, stored), loggerFactory),
        gauge,
        loggerFactory,
      )

    "set the gauge from the stored timestamp on read" in {
      val gauge = metrics.BulkStorage.latestAcsSnapshotStaging
      progressWith(gauge).readLatestProcessedSnapshotTimestamp.futureValue
      gauge.getValue shouldBe stored
    }

    "not move the gauge back on read" in {
      val gauge = metrics.BulkStorage.latestAcsSnapshotStaging
      gauge.updateValue(ahead)
      progressWith(gauge).readLatestProcessedSnapshotTimestamp.futureValue
      gauge.getValue shouldBe ahead
    }

    "clear the gauge on reset" in {
      val gauge = metrics.BulkStorage.latestAcsSnapshotStaging
      gauge.updateValue(ahead)
      progressWith(gauge).reset.futureValue
      gauge.getValue shouldBe CantonTimestamp.MinValue
    }
  }
}
