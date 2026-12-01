// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.sv.metrics

import com.daml.metrics.api.MetricHandle.{Counter, LabeledMetricsFactory}
import com.daml.metrics.api.MetricQualification.{Debug, Errors}
import com.daml.metrics.api.{MetricInfo, MetricName, MetricsContext}
import org.lfdecentralizedtrust.splice.environment.SpliceMetrics

class UnavailablePartiesMetrics(metricsFactory: LabeledMetricsFactory) {

  import UnavailablePartiesMetrics.*

  private val prefix: MetricName = SpliceMetrics.MetricsPrefix :+ "sv"

  val batchSplits: Counter =
    metricsFactory.counter(
      MetricInfo(
        name = prefix :+ "batch_splits",
        summary = "The number of batch splits made to isolate unavailable parties",
        description =
          "The number of times a failing batch was split in two while isolating a vetting failure.",
        qualification = Debug,
      )
    )(MetricsContext.Empty)

  val partyExclusions: Counter =
    metricsFactory.counter(
      MetricInfo(
        name = prefix :+ "party_exclusions",
        summary = "The number of parties excluded as unavailable",
        description = "The number of parties added to the unavailable parties, per reason.",
        qualification = Debug,
        labelsWithDescription = Map(
          ReasonLabel -> s"Why the party was excluded: $Unresponsiveness or $VettingError"
        ),
      )
    )(MetricsContext.Empty)

  val unproductiveTriggerAttempts: Counter =
    metricsFactory.counter(
      MetricInfo(
        name = prefix :+ "unproductive_trigger_attempt",
        summary = "The number of trigger attempts that failed because of unavailable parties",
        description =
          "The number of trigger attempts in which at least one task failed or was skipped because of unavailable parties.",
        qualification = Errors,
      )
    )(MetricsContext.Empty)

  def recordBatchSplit(): Unit = batchSplits.inc()(MetricsContext.Empty)

  def recordExclusions(reason: String, count: Int): Unit =
    if (count > 0) partyExclusions.inc(count.toLong)(MetricsContext(ReasonLabel -> reason))

  def recordUnproductiveAttempt(): Unit = unproductiveTriggerAttempts.inc()(MetricsContext.Empty)
}

object UnavailablePartiesMetrics {
  val ReasonLabel = "reason"
  val Unresponsiveness = "unresponsiveness"
  val VettingError = "vetting_error"
}
