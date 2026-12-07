// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.sv.automation.singlesv

import com.daml.metrics.api.{MetricInfo, MetricName, MetricsContext}
import com.daml.metrics.api.MetricHandle.{Gauge, LabeledMetricsFactory, Timer}
import com.daml.metrics.api.MetricQualification.{Debug, Latency}
import org.lfdecentralizedtrust.splice.environment.SpliceMetrics

class SequencerPruningMetrics(metricsFactory: LabeledMetricsFactory) extends AutoCloseable {

  val prefix: MetricName = SpliceMetrics.MetricsPrefix :+ "sequencer_pruning"

  val latency: Timer =
    metricsFactory.timer(
      MetricInfo(
        name = prefix :+ "latency",
        summary = "How long it takes to complete a single sequencer pruning request",
        description = "This metric measures the time a single sequencer pruning request takes.",
        qualification = Latency,
      )
    )

  val disabledMembers: Gauge[Int] =
    metricsFactory.gauge(
      MetricInfo(
        name = prefix :+ "disabled_members",
        summary = "How many members had to be disabled for pruning to succeed",
        description =
          "The number of members that have not caught up to the timestamp that we want to prune to and are therefore disabled..",
        qualification = Debug,
      ),
      0,
    )(MetricsContext.Empty)

  val unprunedSpanHours: Gauge[Long] =
    metricsFactory.gauge(
      MetricInfo(
        name = prefix :+ "unpruned_span_hours",
        summary = "How many hours of history the sequencer holds",
        description =
          "The hours between the earliest record time that is not pruned yet and the latest record time this SV app ingested. " +
            "It stays close to the retention period while the sequencer is pruned, and keeps growing when pruning stops.",
        qualification = Debug,
      ),
      0L,
    )(MetricsContext.Empty)

  val retentionHours: Gauge[Long] =
    metricsFactory.gauge(
      MetricInfo(
        name = prefix :+ "retention_hours",
        summary = "The configured retention period of sequencer pruning, in hours",
        description =
          "The retention period that sequencer pruning is configured with, to compare the unpruned span against.",
        qualification = Debug,
      ),
      0L,
    )(MetricsContext.Empty)

  override def close() = {
    disabledMembers.close()
    unprunedSpanHours.close()
    retentionHours.close()
  }
}
