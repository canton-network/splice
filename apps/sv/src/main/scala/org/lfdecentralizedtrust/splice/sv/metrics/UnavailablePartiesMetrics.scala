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
        summary = "The total number of batch splits",
        description =
          "The total number of times a failing batch was split in two while isolating a vetting failure, summed over all batches. It does not show how many splits a single batch needed.",
        qualification = Debug,
        labelsWithDescription = Map(TriggerNameLabel -> TriggerNameDescription),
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
          ReasonLabel -> s"Why the party was excluded: $Unresponsiveness or $VettingError",
          TriggerNameLabel -> TriggerNameDescription,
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
        labelsWithDescription = Map(TriggerNameLabel -> TriggerNameDescription),
      )
    )(MetricsContext.Empty)

  val unprocessedContracts: Counter =
    metricsFactory.counter(
      MetricInfo(
        name = prefix :+ "unprocessed_contracts",
        summary =
          "The number of contracts not processed because of unavailable parties (includes duplicates)",
        description =
          "The number of contracts in batches that failed or were skipped because of unavailable parties, incremented together with the unproductive trigger attempts.",
        qualification = Errors,
        labelsWithDescription = Map(TriggerNameLabel -> TriggerNameDescription),
      )
    )(MetricsContext.Empty)

  val taskFailures: Counter =
    metricsFactory.counter(
      MetricInfo(
        name = prefix :+ "task_failures",
        summary =
          "The number of tasks that failed for a reason unrelated to unavailable parties (includes duplicates)",
        description =
          "The number of single tasks that failed with an unexpected error, e.g. due to contention.",
        qualification = Errors,
        labelsWithDescription = Map(
          TriggerNameLabel -> TriggerNameDescription,
          ErrorCodeLabel -> "The error code of the failure",
        ),
      )
    )(MetricsContext.Empty)

  def recordTaskFailure(triggerName: String, errorCode: String): Unit =
    taskFailures.inc()(MetricsContext(TriggerNameLabel -> triggerName, ErrorCodeLabel -> errorCode))

  def recordBatchSplit(triggerName: String): Unit =
    batchSplits.inc()(MetricsContext(TriggerNameLabel -> triggerName))

  def recordExclusions(triggerName: String, reason: String, count: Int): Unit =
    if (count > 0)
      partyExclusions.inc(count.toLong)(
        MetricsContext(TriggerNameLabel -> triggerName, ReasonLabel -> reason)
      )

  def recordUnproductiveAttempt(triggerName: String, unprocessed: Int): Unit = {
    val context = MetricsContext(TriggerNameLabel -> triggerName)
    unproductiveTriggerAttempts.inc()(context)
    unprocessedContracts.inc(unprocessed.toLong)(context)
  }
}

object UnavailablePartiesMetrics {
  val TriggerNameLabel = "trigger_name"
  private val TriggerNameDescription = "The name of the trigger that hit unavailable parties"
  val ReasonLabel = "reason"
  val ErrorCodeLabel = "error_code"
  val Unresponsiveness = "unresponsiveness"
  val VettingError = "vetting_error"
}
