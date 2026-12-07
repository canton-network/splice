// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.metrics

import com.daml.metrics.api.MetricHandle.{Counter, LabeledMetricsFactory}
import com.daml.metrics.api.MetricQualification.Errors
import com.daml.metrics.api.{MetricInfo, MetricName, MetricsContext}
import org.lfdecentralizedtrust.splice.environment.SpliceMetrics

/** Metrics of the conversion of vote results in [[org.lfdecentralizedtrust.splice.scan.store.db.DbVotesStore]]. */
class VotesStoreConversionMetrics(metricsFactory: LabeledMetricsFactory)(implicit
    metricsContext: MetricsContext
) {
  private val prefix: MetricName = SpliceMetrics.MetricsPrefix :+ "scan" :+ "votes_store"

  val failedConversions: Counter = metricsFactory.counter(
    MetricInfo(
      name = prefix :+ "failed_conversions",
      summary =
        "The number of failed attempts to convert a vote result to the JSON of the JSON Ledger API",
      description = "Counts the vote results that could not be decoded when they were ingested, " +
        "or converted from the JSON that older app versions stored, since the app started. " +
        "Such vote results are served with an error instead of the vote result, and converted again " +
        "when the app starts, which counts them again if they still fail. " +
        "Any value other than 0 indicates a bug in Scan.",
      qualification = Errors,
    )
  )(metricsContext)
}
