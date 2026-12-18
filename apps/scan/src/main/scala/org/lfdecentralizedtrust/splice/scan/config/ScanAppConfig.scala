// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.scan.config

import com.digitalasset.canton.SynchronizerAlias
import com.digitalasset.canton.config.*
import com.digitalasset.canton.config.RequireTypes.PositiveInt
import com.digitalasset.canton.data.CantonTimestamp
import org.apache.pekko.http.scaladsl.model.Uri
import org.lfdecentralizedtrust.splice.config.{
  AutomationConfig,
  HttpClientConfig,
  NetworkAppClientConfig,
  ParticipantClientConfig,
  S3Config,
  SpliceBackendConfig,
  SpliceInstanceNamesConfig,
  SpliceParametersConfig,
  SplicePostgresConfig,
}
import org.lfdecentralizedtrust.splice.store.Limit

import java.time.Instant

trait BaseScanAppConfig {}

final case class ScanSynchronizerConfig(
    sequencer: FullClientConfig,
    mediator: FullClientConfig,
    cantonBft: Option[CantonBftPeerConfig],
)

final case class MediatorVerdictIngestionConfig(
    /** Max verdicts items for DB insert batch. */
    batchSize: Int = 50
)

/** Copying the bulk storage objects before this Scan's history start from
  * other SVs. On by default; it only runs with bulk storage, and copies
  * nothing on a Scan whose history starts at genesis.
  */
final case class BulkStorageBackfillingConfig(
    enabled: Boolean = true,
    pollingInterval: NonNegativeFiniteDuration = NonNegativeFiniteDuration.ofSeconds(30),
    noPeerWillHoldRetryInterval: NonNegativeFiniteDuration =
      NonNegativeFiniteDuration.ofMinutes(10),
    downloadParallelism: Int = 1,
    pageSize: Int = Limit.DefaultMaxPageSize,
)

/** Loading update history from this Scan's own bulk storage into the database,
  * for the times before its history start. On by default; it only runs with
  * bulk storage ([[BulkStorageConfig.loadsUpdateHistory]]), needs
  * [[BulkStorageBackfillingConfig]], and loads nothing on a Scan whose history
  * starts at genesis.
  *
  * @param pollingInterval how long to wait when the next segment is not
  *   committed in bulk storage yet
  * @param batchSize number of updates inserted per database transaction
  * @param maxLineBytes the longest encoded update that can be read from bulk
  *   storage
  */
final case class UpdateHistoryLoadConfig(
    enabled: Boolean = true,
    pollingInterval: NonNegativeFiniteDuration = NonNegativeFiniteDuration.ofSeconds(30),
    batchSize: Int = ScanAppBackendConfig.DefaultUpdateHistoryBackfillBatchSize,
    maxLineBytes: Int = 64 * 1024 * 1024,
    acsSnapshotSeedBatchSize: PositiveInt = PositiveInt.tryCreate(500),
) {
  require(pollingInterval.underlying.toMillis > 0, "pollingInterval must be positive")
  require(batchSize > 0, "batchSize must be positive")
  require(maxLineBytes > 0, "maxLineBytes must be positive")
}

final case class BulkStorageConfig(
    /** When new snapshot is not yet available, how long to wait for a new one. */
    snapshotPollingInterval: NonNegativeFiniteDuration = NonNegativeFiniteDuration.ofSeconds(30),
    // When more updates are not yet available, how long to wait for more.
    updatesPollingInterval: NonNegativeFiniteDuration = NonNegativeFiniteDuration.ofSeconds(30),
    // When BFT was not reached on objects, how long to wait before retrying.
    bftRetryInterval: NonNegativeFiniteDuration = NonNegativeFiniteDuration.ofSeconds(30),
    // The maximum parallelization for uploading multiple parts of the same object
    maxParallelPartUploads: Int = 4,
    maxParallelObjectCopy: PositiveInt = PositiveInt.tryCreate(5),
    maxParallelObjectDelete: PositiveInt = PositiveInt.tryCreate(5),
    staging: Option[S3Config] = None,
    committed: Option[S3Config] = None,
    bftCheckEnabled: Boolean = true,
    // temporary buffer size for zstd compression, safe to modify locally
    tmpBufferSize: Int = 1024 * 1024 * 10,
    // Number of elements to read from the DB at once when reading updates or snapshots for bulk storage. Safe to modify locally.
    dbReadChunkSize: Int = 100,
    /** When enabled, the app will reset all progress markers thus force recomputing data from genesis.
      * Note that this does not delete any existing data, you usually would want to do that before setting
      * this flag. Also, after restarting the app once with this flag enabled, you'd want to disable it back
      * to avoid having the markers reset on every restart.
      * TODO(#6251): this makes sense for initial stages of testing&deploying bulk storage, in case of
      *   encountered issues, but will not make sense when we start pruning the data from scan. We should remove
      *   this before starting to prune data.
      */
    debugForceStartFromGenesis: Boolean = false,
    /** When enabled, the app forgets its recorded history start on startup, so it is determined again from the
      * current data (founding SV, history backfilled from genesis, or the DSO party hosting time). The history start
      * decides where bulk storage backfilling stops and which times this Scan answers as backfilling. If bulk
      * storage progress was already built on a wrong history start, also set debugForceStartFromGenesis.
      * As with that flag, restart once with it enabled and then disable it again.
      */
    debugReresolveHistoryStart: Boolean = false,
    /** A list of S3 object keys that this instance should not save to the committed bucket, and instead only
      * delete from staging. To be used only in extreme cases where we decide to accept a BFT disagreement,
      * and have the (minority of) disagreeing instances simply skip the broken objects.
      * Should typically be used in test environments only.
      */
    debugObjectsToNotCommit: Seq[String] = Seq.empty,
    backfilling: BulkStorageBackfillingConfig = BulkStorageBackfillingConfig(),
    updateHistoryLoad: UpdateHistoryLoadConfig = UpdateHistoryLoadConfig(),
) {

  /** Whether this Scan has bulk storage: both buckets are configured. */
  private[this] def isConfigured: Boolean = staging.isDefined && committed.isDefined

  /** Bulk storage needs both buckets: with only one it stays off. */
  def hasOnlyOneBucket: Boolean = staging.isDefined != committed.isDefined

  /** Whether this Scan loads its update history from bulk storage, which
    * needs bulk storage. A Scan without it backfills its update history from
    * peers as configured.
    */
  def loadsUpdateHistory: Boolean = updateHistoryLoad.enabled && isConfigured
}

/** @param miningRoundsCacheTimeToLiveOverride Intended only for testing!
  *                                            By default depends on the `tickDuration` of rounds. This setting overrides that.
  */
case class ScanAppBackendConfig(
    override val adminApi: AdminServerConfig = AdminServerConfig(),
    override val storage: DbConfig,
    postgres: SplicePostgresConfig = SplicePostgresConfig(),
    svUser: String,
    override val participantClient: ParticipantClientConfig,
    synchronizerNodes: ScanSynchronizerNodesConfig,
    override val automation: AutomationConfig = AutomationConfig(),
    mediatorVerdictIngestion: MediatorVerdictIngestionConfig = MediatorVerdictIngestionConfig(),
    isFirstSv: Boolean = false,
    // Max rounding error tolerated wrt actual total of minting allowances
    // and the per-round minting allowance from the CC whitepaper.
    rewardMintingAllowanceTolerance: BigDecimal = BigDecimal(0.1),
    // Reward-accounting data is retained for this duration and may get pruned afterwards.
    rewardAccountingRetentionPeriod: NonNegativeFiniteDuration =
      NonNegativeFiniteDuration.ofDays(7),
    miningRoundsCacheTimeToLiveOverride: Option[NonNegativeFiniteDuration] = None,
    enableForcedAcsSnapshots: Boolean = false,
    // TODO(#8518): remove once no SV config sets it anymore
    perAcsSnapshotTablesEnabled: Boolean = true,
    analyzableTimeWindow: AnalyzableTimeWindowConfig = AnalyzableTimeWindowConfig(),
    pruning: ScanPruningConfig = ScanPruningConfig(),
    // The migration id is normally read from the DB (the highest known migration id in the
    // update history). It only needs to be resolved from a sponsor to bootstrap a node that does
    // not yet have any migration id in its DB (e.g. a freshly joining scan). In that case, the
    // migration id is fetched from the sponsor scan configured via `sponsorScanUrl`, the same way
    // a joining SV fetches it from its sponsoring SV.
    sponsorScanUrl: Option[NetworkAppClientConfig] = None,
    parameters: SpliceParametersConfig = SpliceParametersConfig(),
    spliceInstanceNames: SpliceInstanceNamesConfig,
    updateHistoryBackfillEnabled: Boolean = true,
    updateHistoryBackfillBatchSize: Int =
      ScanAppBackendConfig.DefaultUpdateHistoryBackfillBatchSize,
    updateHistoryBackfillImportUpdatesEnabled: Boolean = true,
    updateHistoryMaxPageSize: Int = Limit.DefaultMaxPageSize,
    updateHistoryPartitionRunwayDays: Int = 7,
    txLogBackfillEnabled: Boolean = true,
    txLogBackfillBatchSize: Int = 100,
    votesStoreBackfillingEnabled: Boolean = true,
    votesStoreBackfillingPollingInterval: NonNegativeFiniteDuration =
      NonNegativeFiniteDuration.ofSeconds(10),
    votesStoreBackfillingPageSize: Int = 100,
    // The scan of the founding SV copies the votes from its update history instead of from its peers,
    // if that starts with the founding transaction of the network and is at most this much history to read.
    votesStoreBackfillingMaxLocalHistory: NonNegativeFiniteDuration =
      NonNegativeFiniteDuration.ofDays(30),
    // Empties the votes store, so that it is backfilled from peers again. One-off recovery for a
    // store whose contents are wrong; see BackfilledStoreReset for how the token is obtained.
    votesStoreResetToken: Option[String] = None,
    dsoRulesStoreBackfillingEnabled: Boolean = true,
    dsoRulesStoreBackfillingPollingInterval: NonNegativeFiniteDuration =
      NonNegativeFiniteDuration.ofSeconds(10),
    dsoRulesStoreBackfillingPageSize: Int = 100,
    // Like votesStoreBackfillingMaxLocalHistory, but for the DsoRules store.
    dsoRulesStoreBackfillingMaxLocalHistory: NonNegativeFiniteDuration =
      NonNegativeFiniteDuration.ofDays(30),
    // How much of the partitioned update history to read at once to look for DsoRules, as it has no index on
    // the template.
    dsoRulesStoreBackfillingWindow: NonNegativeFiniteDuration = NonNegativeFiniteDuration.ofDays(1),
    // Like votesStoreResetToken, for the DsoRules store.
    dsoRulesStoreResetToken: Option[String] = None,
    cache: ScanCacheConfig = ScanCacheConfig(),
    acsStoreDescriptorUserVersion: Option[Long] = None,
    txLogStoreDescriptorUserVersion: Option[Long] = None,
    activityIngestionUserVersion: Option[Long] = None,
    bulkStorage: BulkStorageConfig = BulkStorageConfig(),
    tokenStandardSettlement: TokenStandardConfig.SettlementConfig =
      TokenStandardConfig.SettlementConfig(),
    publicUrl: Option[Uri] = None,
    // The thresholdDate from which external transaction hashes are included in the updates from internal ScanAPIs.
    // TODO(#4249): use on-ledger synchronization for switching record times
    externalTransactionHashThresholdTime: Option[Instant] =
      ScanAppBackendConfig.DefaultExternalTransactionHashThresholdTime,
    globalSynchronizerAlias: SynchronizerAlias = SynchronizerAlias.tryCreate("global"),
    rollForwardLsu: Option[ScanRollForwardLsuConfig] = None,
    // Set to false to disable the DB-level exclusive lock that prevents two scan instances
    // from running concurrently against the same database.  Only disable for migration scenarios
    // where intentional overlap is required.
    instanceLockEnabled: Boolean = true,
) extends SpliceBackendConfig
    with BaseScanAppConfig {
  require(
    updateHistoryPartitionRunwayDays > 0,
    "updateHistoryPartitionRunwayDays cannot be below 1 day",
  )
  require(
    updateHistoryPartitionRunwayDays < 365,
    "Large values of updateHistoryPartitionRunwayDays can delay startup or affect performance by having too many tables.",
  )
  override val nodeTypeName: String = "scan"

  override def clientAdminApi: ClientConfig = adminApi.clientConfig

  require(
    perAcsSnapshotTablesEnabled,
    "per-acs-snapshot-tables-enabled can no longer be disabled: ACS snapshots are always stored in per-snapshot tables",
  )
}

case class AnalyzableTimeWindowConfig(
    duration: NonNegativeDuration = AnalyzableTimeWindowConfig.UnlimitedAtw
) {
  require(
    duration.duration >= AnalyzableTimeWindowConfig.MinimumAtw.duration,
    s"The analyzable time window must be at least ${AnalyzableTimeWindowConfig.MinimumAtw}",
  )
}
object AnalyzableTimeWindowConfig {
  private val MinimumAtw = NonNegativeDuration.tryFromJavaDuration(java.time.Duration.ofDays(7L))
  val UnlimitedAtw: NonNegativeDuration =
    NonNegativeDuration.tryFromDuration(scala.concurrent.duration.Duration.Inf)

}

final case class ScanPruningConfig(
    snapshots: ScanSnapshotPruningConfig = ScanSnapshotPruningConfig(),
    updateHistory: ScanUpdateHistoryPruningConfig = ScanUpdateHistoryPruningConfig(),
)

final case class ScanSnapshotPruningConfig(
    enabled: Boolean = false
)

final case class ScanUpdateHistoryPruningConfig(
    enabled: Boolean = false
)

final case class ScanRollForwardLsuConfig(
    upgradeTime: Option[
      CantonTimestamp
    ] // If not set, we assume that there is an LsuAnnouncement on the legacy synchronizer.
)

object ScanAppBackendConfig {

  /** Updates inserted per database transaction when filling in update
    * history, from peers or from bulk storage.
    */
  val DefaultUpdateHistoryBackfillBatchSize: Int = 100

  val DefaultExternalTransactionHashThresholdTime: Option[Instant] =
    Some(java.time.Instant.parse("2030-01-01T00:00:00Z"))
}

final case class ScanSynchronizerNodesConfig(
    current: ScanSynchronizerConfig,
    successor: Option[ScanSynchronizerConfig],
    legacy: Option[ScanSynchronizerConfig],
)

final case class ScanCacheConfig(
    svNodeState: CacheConfig = CacheConfig(
      ttl = NonNegativeFiniteDuration.ofSeconds(30),
      maxSize = 100,
    ),
    openMiningRounds: CacheConfig = CacheConfig(
      ttl = NonNegativeFiniteDuration.ofSeconds(30),
      maxSize = 1,
    ),
    amuletRules: CacheConfig = CacheConfig(
      ttl = NonNegativeFiniteDuration.ofSeconds(30),
      maxSize = 1,
    ),
    ansRules: CacheConfig = CacheConfig(
      ttl = NonNegativeFiniteDuration.ofSeconds(30),
      maxSize = 1,
    ),
    totalRewardsCollected: CacheConfig = CacheConfig(
      ttl = NonNegativeFiniteDuration.ofMinutes(2),
      maxSize = 1,
    ),
    rewardsCollectedInRound: CacheConfig = CacheConfig(
      ttl = NonNegativeFiniteDuration.ofMinutes(1),
      maxSize = 1000,
    ),
    roundOfLatestData: CacheConfig = CacheConfig(
      ttl = NonNegativeFiniteDuration.ofSeconds(30),
      maxSize = 1,
    ),
    topProvidersByAppRewards: CacheConfig = CacheConfig(
      ttl = NonNegativeFiniteDuration.ofMinutes(2),
      maxSize = 2000,
    ),
    topValidators: CacheConfig = CacheConfig(
      ttl = NonNegativeFiniteDuration.ofMinutes(2),
      maxSize = 2000,
    ),
    validatorLicenseByValidator: CacheConfig = CacheConfig(
      ttl = NonNegativeFiniteDuration.ofMinutes(1),
      maxSize = 1000,
    ),
    totalPurchasedMemberTraffic: CacheConfig = CacheConfig(
      ttl = NonNegativeFiniteDuration.ofMinutes(1),
      maxSize = 2000,
    ),
    cachedByParty: CacheConfig = CacheConfig(
      ttl = NonNegativeFiniteDuration.ofMinutes(1),
      maxSize = 2000,
    ),
    voteRequests: CacheConfig = CacheConfig(
      ttl = NonNegativeFiniteDuration.ofMinutes(1),
      maxSize = 1000,
    ),
    internedStrings: CacheConfig = CacheConfig(
      ttl = NonNegativeFiniteDuration.ofDays(365L),
      maxSize = 10000,
    ),
)

final case class CacheConfig(
    ttl: NonNegativeFiniteDuration,
    maxSize: Long,
)

case class ScanAppClientConfig(
    adminApi: NetworkAppClientConfig,

    /** Configures how long clients cache the AmuletRules they receive from the ScanApp
      * before rehydrating their cached value. In general, clients have a mechanism to invalidate
      * their AmuletRules cache if it becomes outdated, however, as a safety-layer we
      * invalidate it periodically because no CC transactions on a node could go through
      * if its AmuletRules cache is outdated and the client never notices and rehydrates it.
      */
    amuletRulesCacheTimeToLive: NonNegativeFiniteDuration = NonNegativeFiniteDuration.ofMinutes(10),
) extends HttpClientConfig
    with BaseScanAppConfig {
  override def clientAdminApi: NetworkAppClientConfig = adminApi
}

object ScanAppClientConfig {
  val DefaultAmuletRulesCacheTimeToLive: NonNegativeFiniteDuration =
    NonNegativeFiniteDuration.ofMinutes(10)

  val DefaultScansRefreshInterval: NonNegativeFiniteDuration =
    NonNegativeFiniteDuration.ofMinutes(10)
}
