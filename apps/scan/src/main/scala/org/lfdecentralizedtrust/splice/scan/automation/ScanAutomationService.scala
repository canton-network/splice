// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.scan.automation

import org.apache.pekko.stream.Materializer
import org.lfdecentralizedtrust.splice.automation.{
  AutomationServiceCompanion,
  UpdateHistoryPartitionMaintenanceTrigger,
  SpliceAppAutomationService,
  SqlIndexInitializationTrigger,
  TxLogBackfillingTrigger,
  UpdateIngestionService,
}
import org.lfdecentralizedtrust.splice.config.UpgradesConfig
import org.lfdecentralizedtrust.splice.environment.{
  PackageVersionSupport,
  RetryProvider,
  SpliceLedgerClient,
}
import org.lfdecentralizedtrust.splice.http.HttpClient
import org.lfdecentralizedtrust.splice.scan.config.ScanAppBackendConfig
import org.lfdecentralizedtrust.splice.store.{
  DomainTimeSynchronization,
  KeyValueStore,
  UpdateHistory,
}
import org.lfdecentralizedtrust.splice.scan.store.{
  AcsSnapshotStore,
  AppActivityStore,
  ScanRewardsReferenceStore,
  ScanStore,
}
import org.lfdecentralizedtrust.splice.store.AppStoreWithIngestion.SpliceLedgerConnectionPriority
import org.lfdecentralizedtrust.splice.scan.store.bulk.{AcsSnapshotSeed, BulkStorageReader}
import org.lfdecentralizedtrust.splice.scan.store.db.{
  DbScanAppRewardsStore,
  DbScanVerdictStore,
  DbVotesStore,
}
import org.lfdecentralizedtrust.splice.scan.store.dsorulesbackfilling.DsoRulesBackfillingStore
import org.lfdecentralizedtrust.splice.scan.store.historystart.{HistoryReadiness, ScanHistoryStart}
import org.lfdecentralizedtrust.splice.scan.store.votesbackfilling.VotesBackfillingStore
import org.lfdecentralizedtrust.splice.util.TemplateJsonDecoder
import com.digitalasset.canton.logging.NamedLoggerFactory
import com.digitalasset.canton.resource.DbStorage
import com.digitalasset.canton.time.Clock
import com.digitalasset.canton.topology.PartyId
import io.opentelemetry.api.trace.Tracer
import org.lfdecentralizedtrust.splice.scan.config.ScanStorageConfigs.scanStorageConfigV1

import scala.concurrent.ExecutionContextExecutor

/** Manages background automation that runs on a CC Scan app. */
class ScanAutomationService(
    config: ScanAppBackendConfig,
    clock: Clock,
    ledgerClient: SpliceLedgerClient,
    retryProvider: RetryProvider,
    protected val loggerFactory: NamedLoggerFactory,
    store: ScanStore,
    val updateHistory: UpdateHistory,
    appRewardsStore: DbScanAppRewardsStore,
    appActivityStore: AppActivityStore,
    storage: DbStorage,
    snapshotStore: AcsSnapshotStore,
    svParty: PartyId,
    svName: String,
    upgradesConfig: UpgradesConfig,
    packageVersionSupport: PackageVersionSupport,
    historyReadiness: HistoryReadiness,
    kvStore: KeyValueStore,
    acsSnapshotSeed: Option[AcsSnapshotSeed],
    acsSnapshotSeedProgress: AcsSnapshotSeed.Progress,
)(implicit
    ec: ExecutionContextExecutor,
    mat: Materializer,
    tracer: Tracer,
    httpClient: HttpClient,
    templateJsonDecoder: TemplateJsonDecoder,
) extends SpliceAppAutomationService(
      config.automation,
      clock,
      // scan only does reads so no need to block anything.
      DomainTimeSynchronization.Noop,
      store,
      ledgerClient,
      retryProvider,
      config.parameters,
      packageVersionSupport,
    ) {
  override def companion
      : org.lfdecentralizedtrust.splice.scan.automation.ScanAutomationService.type =
    ScanAutomationService

  def registerRewardComputationTrigger(
      rewardsReferenceStore: ScanRewardsReferenceStore
  ): Unit =
    registerTrigger(
      new RewardComputationTrigger(
        appRewardsStore,
        appActivityStore,
        rewardsReferenceStore,
        updateHistory,
        triggerContext,
      )
    )

  def registerHistoryStartTrigger(historyStart: ScanHistoryStart): Unit =
    registerTrigger(new ScanHistoryStartTrigger(historyStart, triggerContext))

  def registerVotesStoreTranscodeTrigger(votesStore: DbVotesStore): Unit =
    registerTrigger(
      new VotesStoreTranscodeTrigger(
        votesStore,
        VotesStoreTranscodeTrigger.DefaultBatchSize,
        triggerContext,
      )
    )

  def registerPruneRewardAccountingTrigger(
      rewardsReferenceStore: ScanRewardsReferenceStore,
      verdictStore: DbScanVerdictStore,
  ): Unit =
    registerTrigger(
      new PruneRewardAccountingTrigger(
        appRewardsStore,
        rewardsReferenceStore,
        verdictStore,
        updateHistory,
        config.rewardAccountingRetentionPeriod,
        triggerContext,
      )
    )

  def registerPruneUpdateHistoryTrigger(
      bulkStorage: BulkStorageReader,
      dsoRulesStore: DsoRulesBackfillingStore,
      votesStore: VotesBackfillingStore,
  ): Unit =
    registerTrigger(
      new PruneUpdateHistoryTrigger(
        updateHistory,
        bulkStorage,
        historyReadiness,
        snapshotStore,
        dsoRulesStore,
        votesStore,
        triggerContext,
      )
    )

  registerUpdateHistoryIngestion(updateHistory)
  registerTrigger(
    new UpdateHistoryPartitionMaintenanceTrigger(
      updateHistory,
      triggerContext,
    )
  )

  def registerRewardsReferenceStoreIngestion(
      rewardsReferenceStore: ScanRewardsReferenceStore
  ): Unit =
    registerService(
      new UpdateIngestionService(
        rewardsReferenceStore.getClass.getSimpleName,
        rewardsReferenceStore.multiDomainAcsStore.ingestionSink,
        connection(SpliceLedgerConnectionPriority.High),
        config.automation,
        triggerContext.clock,
        backoffClock = triggerContext.pollingClock,
        triggerContext.retryProvider,
        packageVersionSupport,
        triggerContext.loggerFactory,
      )
    )

  if (config.updateHistoryBackfillEnabled) {
    registerTrigger(
      new ScanHistoryBackfillingTrigger(
        store,
        updateHistory,
        svName,
        ledgerClient,
        config.updateHistoryBackfillBatchSize,
        config.updateHistoryBackfillImportUpdatesEnabled,
        svParty,
        upgradesConfig,
        triggerContext,
      )
    )
  }
  registerTrigger(
    new AcsSnapshotTrigger(
      snapshotStore,
      updateHistory,
      scanStorageConfigV1,
      config.perAcsSnapshotTablesEnabled,
      historyReadiness,
      triggerContext,
    )
  )
  acsSnapshotSeed.foreach(seed =>
    registerTrigger(
      new AcsSnapshotSeedTrigger(
        snapshotStore,
        seed,
        acsSnapshotSeedProgress,
        historyReadiness,
        triggerContext,
      )
    )
  )
  if (config.perAcsSnapshotTablesEnabled) {
    registerTrigger(
      new AcsSnapshotIndexTrigger(
        snapshotStore,
        triggerContext,
      )
    )
  }
  if (config.pruning.snapshots.enabled) {
    registerTrigger(
      new PruneAcsSnapshotsTrigger(
        snapshotStore,
        scanStorageConfigV1,
        kvStore,
        triggerContext,
      )
    )
  }
  // The acs snapshot backfilling trigger should not attempt to backfill snapshots unless the
  // backfilling UpdateHistory is fully enabled and complete.
  if (config.updateHistoryBackfillEnabled && config.updateHistoryBackfillImportUpdatesEnabled) {
    registerTrigger(
      new AcsSnapshotBackfillingTrigger(
        snapshotStore,
        updateHistory,
        scanStorageConfigV1,
        triggerContext,
      )
    )
  }
  if (config.txLogBackfillEnabled) {
    registerTrigger(
      new TxLogBackfillingTrigger(
        store,
        updateHistory,
        config.txLogBackfillBatchSize,
        triggerContext,
      )
    )
  }
  registerTrigger(
    SqlIndexInitializationTrigger(
      storage,
      triggerContext,
    )
  )
}

object ScanAutomationService extends AutomationServiceCompanion {
  override protected[this] def expectedTriggerClasses: Seq[Nothing] = Seq.empty
}
