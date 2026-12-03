// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.metrics

import better.files.File
import com.daml.metrics.api.MetricsContext
import com.digitalasset.canton.config.ProcessingTimeout
import com.digitalasset.canton.discard.Implicits.DiscardOps
import com.digitalasset.canton.logging.NamedLoggerFactory
import com.digitalasset.canton.metrics.{MetricDoc, MetricsDocGenerator}
import com.digitalasset.canton.topology.{ParticipantId, PartyId}
import org.lfdecentralizedtrust.splice.admin.api.client.DamlGrpcClientMetrics
import org.lfdecentralizedtrust.splice.automation.{TriggerMetrics, TxLogBackfillingTrigger}
import org.lfdecentralizedtrust.splice.scan.automation.{
  AcsSnapshotTriggerBase,
  ScanHistoryBackfillingTrigger,
}
import org.lfdecentralizedtrust.splice.scan.store.bulk.BulkStorage
import org.lfdecentralizedtrust.splice.scan.store.db.DbScanStoreMetrics
import org.lfdecentralizedtrust.splice.scan.metrics.{
  RewardAccountingPruningMetrics,
  RewardComputationMetrics,
  ScanMediatorVerdictIngestionMetrics,
  VotesStoreConversionMetrics,
}
import org.lfdecentralizedtrust.splice.sv.automation.singlesv.SequencerPruningMetrics
import org.lfdecentralizedtrust.splice.sv.automation.{
  AmuletPriceMetricsTrigger,
  ReportSvStatusMetricsExportTrigger,
  RewardMetricsTrigger,
  VoteRequestMetricsTrigger,
}
import org.lfdecentralizedtrust.splice.sv.metrics.UnavailablePartiesMetrics
import org.lfdecentralizedtrust.splice.sv.store.db.DbSvDsoStoreMetrics
import org.lfdecentralizedtrust.splice.store.StoreMetrics
import org.lfdecentralizedtrust.splice.sv.automation.confirmation.{
  CalculateRewardsTriggerBase,
  SummarizingMiningRoundTrigger,
}
import org.lfdecentralizedtrust.splice.sv.automation.delegatebased.ProcessRewardsTriggerBase
import org.lfdecentralizedtrust.splice.validator.metrics.TopologyMetrics
import org.lfdecentralizedtrust.splice.wallet.metrics.{AmuletMetrics, TreasuryMetrics}

final case class GeneratedMetrics(
    common: List[MetricDoc.Item],
    validator: List[MetricDoc.Item],
    sv: List[MetricDoc.Item],
    scan: List[MetricDoc.Item],
) {
  def render(): String =
    Seq(
      s"""|..
          |   Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
          |..
          |   SPDX-License-Identifier: Apache-2.0
          |
          |.. _metrics-reference:
          |
          |Metrics Reference
          |=================
          |""".stripMargin,
      renderSection("Common", common),
      renderSection("Validator", validator),
      renderSection("SV", sv),
      renderSection("Scan", scan),
    ).mkString("\n")

  def renderSection(prefix: String, metrics: List[MetricDoc.Item]): String = {
    val header = s"$prefix Metrics"
    (Seq(
      s".. _${prefix.toLowerCase}-metrics-reference:",
      "",
      header,
      "+" * header.length,
    ) ++
      // We seem to automatically pull in the daml.cache metrics which make no sense for splice at this point
      metrics.filter(m => !m.name.startsWith("daml.cache")).map(renderMetric(_))).mkString("\n")
  }

  def renderMetric(metric: MetricDoc.Item): String = {
    val name = GeneratedMetrics.rstText(metric.name)
    Seq(
      name,
      "^" * name.length,
      s"* **Summary**: ${GeneratedMetrics.rstText(metric.summary)}",
      s"* **Description**: ${GeneratedMetrics.rstText(metric.description)}",
      s"* **Type**: ${GeneratedMetrics.rstText(metric.metricType)}",
      s"* **Qualification**: ${GeneratedMetrics.rstText(metric.qualification.toString)}",
      "\n",
    ).mkString("\n")
  }
}

object GeneratedMetrics {
  private val rstMarkup: Set[Char] = raw"\*`_|:".toSet

  def rstText(text: String): String =
    text.trim
      .split("\\s+")
      .filter(_.nonEmpty)
      .mkString(" ")
      .flatMap(c => if (rstMarkup.contains(c)) s"\\$c" else c.toString)
}

object MetricsDocs {
  private def metricsDocs(): GeneratedMetrics = {
    val walletUserParty = PartyId.tryFromProtoPrimitive("wallet_user::namespace")
    val svParty = PartyId.tryFromProtoPrimitive("sv::namespace")
    val generator = new MetricsDocGenerator()
    // common
    new TxLogBackfillingTrigger.TxLogBackfillingMetrics(generator)(MetricsContext.Empty)
    new StoreMetrics(generator)(MetricsContext.Empty)
    new DamlGrpcClientMetrics(generator, "")
    new TriggerMetrics(generator)
    val commonMetrics = generator.getAll()
    generator.reset()
    // validator
    new AmuletMetrics(walletUserParty, generator)
    new TreasuryMetrics(walletUserParty, generator, () => 0L)
    val topologyMetrics = new TopologyMetrics(generator)
    // force creation of a gauge for a dummy participant
    val _ = topologyMetrics.getNumPartiesPerParticipantGauge(
      ParticipantId.tryFromProtoPrimitive("PAR::participantId::namespace")
    )
    val validatorMetrics = generator.getAll()
    generator.reset()
    // sv
    new DbSvDsoStoreMetrics(generator)
    new SequencerPruningMetrics(generator)
    new ReportSvStatusMetricsExportTrigger.SvStatusMetrics(
      ReportSvStatusMetricsExportTrigger.SvId(svParty.toProtoPrimitive, "svName"),
      generator,
    )
    new AmuletPriceMetricsTrigger.AmuletPriceMetrics(generator)
    new RewardMetricsTrigger.RewardMetrics(generator)
    new VoteRequestMetricsTrigger.VoteRequestMetrics(generator)
    new ProcessRewardsTriggerBase.ProcessRewardsMetrics(generator, true)
    new CalculateRewardsTriggerBase.CalculateRewardsMetrics(generator, true)
    new SummarizingMiningRoundTrigger.SummarizingMiningRoundMetrics(generator)
    new UnavailablePartiesMetrics(generator)
    val svMetrics = generator.getAll()
    generator.reset()
    // scan
    new DbScanStoreMetrics(
      generator,
      NamedLoggerFactory.root,
      ProcessingTimeout(),
    )
    new ScanMediatorVerdictIngestionMetrics(generator)
    new ScanHistoryBackfillingTrigger.UpdateHistoryBackfillingMetrics(generator)(
      MetricsContext.Empty
    )
    new ScanHistoryBackfillingTrigger.ImportUpdatesBackfillingMetrics(generator)(
      MetricsContext.Empty
    )
    new AcsSnapshotTriggerBase.AcsSnapshotsMetrics(generator, backfilling = false)(
      MetricsContext.Empty
    )
    new AcsSnapshotTriggerBase.AcsSnapshotsMetrics(generator, backfilling = true)(
      MetricsContext.Empty
    )
    new BulkStorage.BulkStorageMetrics(generator)(MetricsContext.Empty)
    new RewardComputationMetrics(generator)(MetricsContext.Empty)
    new RewardAccountingPruningMetrics(generator)(MetricsContext.Empty)
    new VotesStoreConversionMetrics(generator)(MetricsContext.Empty)
    val scanMetrics = generator.getAll()
    generator.reset()
    GeneratedMetrics(
      commonMetrics,
      validatorMetrics,
      svMetrics,
      scanMetrics,
    )
  }

  def main(args: Array[String]): Unit = {
    val file = File(args(0))
    file.parent.createDirectoryIfNotExists()
    val docs = metricsDocs()
    file.overwrite(docs.render()).discard[File]
  }
}
