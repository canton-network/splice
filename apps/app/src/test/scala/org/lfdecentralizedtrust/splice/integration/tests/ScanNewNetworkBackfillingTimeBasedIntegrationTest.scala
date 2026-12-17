package org.lfdecentralizedtrust.splice.integration.tests

import com.digitalasset.canton.{HasActorSystem, HasExecutionContext}
import com.digitalasset.canton.config.NonNegativeFiniteDuration
import com.digitalasset.canton.data.CantonTimestamp
import org.apache.pekko.http.scaladsl.model.Uri
import org.lfdecentralizedtrust.splice.config.ConfigTransforms
import org.lfdecentralizedtrust.splice.config.ConfigTransforms.{
  ConfigurableApp,
  updateAutomationConfig,
}
import org.lfdecentralizedtrust.splice.console.ScanAppBackendReference
import org.lfdecentralizedtrust.splice.integration.EnvironmentDefinition
import org.lfdecentralizedtrust.splice.integration.tests.SpliceTests.IntegrationTestWithIsolatedEnvironment
import org.lfdecentralizedtrust.splice.scan.admin.http.ScanHttpEncodings
import org.lfdecentralizedtrust.splice.scan.config.{
  BulkStorageBackfillingConfig,
  BulkStorageConfig,
  ScanStorageConfig,
  UpdateHistoryLoadConfig,
}
import org.lfdecentralizedtrust.splice.scan.config.ScanStorageConfigs.scanStorageConfigV1
import org.lfdecentralizedtrust.splice.scan.store.historystart.HistoryStart
import org.lfdecentralizedtrust.splice.store.{HasS3Mock, PageLimit, S3BucketConnectionForTests}
import org.lfdecentralizedtrust.splice.sv.automation.confirmation.{
  CalculateRewardsTrigger,
  SummarizingMiningRoundTrigger,
}
import org.lfdecentralizedtrust.splice.sv.automation.singlesv.{
  LocalSequencerConnectionsTrigger,
  ReceiveSvRewardCouponTrigger,
}
import org.lfdecentralizedtrust.splice.util.{TimeTestUtil, WalletTestUtil}

import java.time.Duration
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

class ScanNewNetworkBackfillingTimeBasedIntegrationTest
    extends IntegrationTestWithIsolatedEnvironment
    with TimeTestUtil
    with WalletTestUtil
    with HasExecutionContext
    with HasActorSystem
    with HasS3Mock {

  private val scanNames = (1 to 4).map(i => s"sv${i}Scan")
  private def bucket(scanName: String, kind: String): String = s"${scanName.toLowerCase}-$kind"

  override val initialBuckets: Seq[String] =
    scanNames.flatMap(name => Seq(bucket(name, "staging"), bucket(name, "committed")))

  override protected def runEventHistorySanityCheck: Boolean = false
  override protected def runUpdateHistorySanityCheck: Boolean = false

  override def environmentDefinition: SpliceEnvironmentDefinition =
    EnvironmentDefinition
      .simpleTopology4SvsWithSimTime(this.getClass.getSimpleName)
      .addConfigTransforms((_, config) =>
        updateAutomationConfig(ConfigurableApp.Sv)(
          _.withPausedTrigger[LocalSequencerConnectionsTrigger]
            .withPausedTrigger[ReceiveSvRewardCouponTrigger]
            // The test does not need rewards. The hourly sim-clock steps time out the in-flight
            // submissions of these triggers, which then trip the medium-priority circuit breaker.
            .withPausedTrigger[SummarizingMiningRoundTrigger]
            .withPausedTrigger[CalculateRewardsTrigger]
        )(config)
      )
      .addConfigTransforms((_, config) =>
        updateAutomationConfig(ConfigurableApp.Scan)(
          _.copy(acsSnapshotTriggerPollingInterval = Some(NonNegativeFiniteDuration.ofHours(1)))
        )(config)
      )
      .addConfigTransforms((_, config) =>
        ConfigTransforms.updateAllScanAppConfigs((name, scanConfig) =>
          scanConfig.copy(
            bulkStorage = BulkStorageConfig(
              snapshotPollingInterval = NonNegativeFiniteDuration.ofSeconds(5),
              updatesPollingInterval = NonNegativeFiniteDuration.ofSeconds(5),
              bftRetryInterval = NonNegativeFiniteDuration.ofSeconds(1),
              staging = Some(s3ConfigMock(bucket(name, "staging"))),
              committed = Some(s3ConfigMock(bucket(name, "committed"))),
              // sv2 joins after genesis, so it turns update history
              // backfilling from peers off by itself. sv1, the founder, has
              // nothing to copy or load.
              backfilling = BulkStorageBackfillingConfig(
                pollingInterval = NonNegativeFiniteDuration.ofSeconds(5)
              ),
              updateHistoryLoad = UpdateHistoryLoadConfig(
                pollingInterval = NonNegativeFiniteDuration.ofSeconds(5)
              ),
            ),
            publicUrl = Some(Uri(s"http://${name.toLowerCase}.example.com")),
          )
        )(config)
      )
      .withManualStart

  private def objectsIn(bucketName: String): Map[String, String] = {
    val connection = new S3BucketConnectionForTests(s3ConfigMock(bucketName), loggerFactory)
    val keys = connection.listObjects.futureValue.contents().asScala.map(_.key()).toSeq
    connection.getChecksums(keys).futureValue.map(o => o.key -> o.checksum).toMap
  }

  private def folderRange(key: String): (CantonTimestamp, CantonTimestamp) =
    scanStorageConfigV1.getStartAndEndTimestampsForFolder(
      scanStorageConfigV1.getSegmentFolderOfObjectKey(key)
    ) match {
      case Right(range) => range
      case Left(err) => fail(s"Unexpected object key $key: $err")
    }

  private def isSnapshot(key: String): Boolean = key.contains("/ACS_")

  private def snapshotTime(key: String): CantonTimestamp = folderRange(key)._1

  private def segmentEnd(key: String): CantonTimestamp = folderRange(key)._2

  private def updatesBefore(firstOwnSegmentStart: CantonTimestamp)(key: String): Boolean =
    !isSnapshot(key) && segmentEnd(key) <= firstOwnSegmentStart

  private def snapshotAtOrBefore(firstOwnSegmentStart: CantonTimestamp)(key: String): Boolean =
    isSnapshot(key) && snapshotTime(key) <= firstOwnSegmentStart

  private def copiedByBackfill(firstOwnSegmentStart: CantonTimestamp)(key: String): Boolean =
    updatesBefore(firstOwnSegmentStart)(key) || snapshotAtOrBefore(firstOwnSegmentStart)(key)

  "copy the founder's first segments to an SV that joins inside the first segment" in {
    implicit env =>
      clue("Start sv1, the founder") {
        startAllSync(sv1ScanBackend, sv1Backend, sv1ValidatorBackend)
      }

      clue(
        "sv1 records genesis as its history start, and completes its backfill and its update history load without copying or loading"
      ) {
        eventually() {
          sv1ScanBackend.appState.historyStart.get.futureValue shouldBe Some(HistoryStart.Genesis)
          val bulkStorage = sv1ScanBackend.appState.bulkStorage.value
          bulkStorage.backfillingProgress.isComplete.futureValue shouldBe true
          bulkStorage.updateHistoryLoadProgress.isLoadComplete().futureValue shouldBe true
          bulkStorage.updateHistoryLoadProgress.readLastLoadedSegment().futureValue shouldBe None
        }
      }

      clue("Start sv2, loading its update history from bulk storage") {
        sv2Backend.startSync()
        sv2ScanBackend.startSync()
      }

      val sv2HistoryStart =
        clue("sv2 records the DSO party hosting time as its history start") {
          eventually() {
            inside(sv2ScanBackend.appState.historyStart.get.futureValue) {
              case Some(start @ HistoryStart.From(_)) => start
            }
          }
        }
      val firstOwnSegmentStart = sv2HistoryStart.firstOwnSegmentStart(scanStorageConfigV1)

      def sv2UpdateHistoryLoaded: Boolean =
        sv2ScanBackend.appState.bulkStorage.value.updateHistoryLoadProgress
          .isLoadComplete()
          .futureValue

      sv2UpdateHistoryLoaded shouldBe false withClue
        "sv2's update history load is not complete before sv1 commits the segments to load"

      def advanceHourlyTo(target: CantonTimestamp): Unit = {
        val hours = Duration.between(getLedgerTime.toInstant, target.toInstant).toHours + 1
        (1L to hours).foreach(_ => advanceTime(Duration.ofHours(1)))
      }

      clue(s"Advance past sv2's first own segment start $firstOwnSegmentStart") {
        advanceHourlyTo(firstOwnSegmentStart.plus(Duration.ofHours(4)))
      }

      def toCopyIn(bucketName: String): Map[String, String] =
        objectsIn(bucketName).filter { case (key, _) =>
          copiedByBackfill(firstOwnSegmentStart)(key)
        }

      clue(
        "sv1 commits the segments before sv2's first own segment, its only peer sv2 answering never"
      ) {
        eventually(timeUntilSuccess = 2.minutes) {
          val committed = toCopyIn(bucket("sv1Scan", "committed"))
          committed.keys.exists(updatesBefore(firstOwnSegmentStart)) shouldBe true
          committed.keys.exists(key =>
            isSnapshot(key) && snapshotTime(key) == firstOwnSegmentStart
          ) shouldBe true
        }
      }

      def stagedOrCommittedBySv2: Map[String, String] =
        objectsIn(bucket("sv2Scan", "staging")) ++ objectsIn(bucket("sv2Scan", "committed"))

      clue(
        "sv2 copies exactly the objects sv1 committed, into staging or already committed, and marks the backfill complete"
      ) {
        eventually(timeUntilSuccess = 2.minutes) {
          sv2ScanBackend.appState.bulkStorage.value.backfillingProgress.isComplete.futureValue shouldBe true
          stagedOrCommittedBySv2.filter { case (key, _) =>
            copiedByBackfill(firstOwnSegmentStart)(key)
          } shouldBe toCopyIn(bucket("sv1Scan", "committed"))
        }
      }

      def ownUpdatesIn(bucketName: String): Map[String, String] =
        objectsIn(bucketName).filter { case (key, _) =>
          !isSnapshot(key) && folderRange(key)._1 >= firstOwnSegmentStart
        }

      val firstOwnSegmentEnd =
        scanStorageConfigV1.computeBulkSnapshotTimeAfter(firstOwnSegmentStart)

      clue(s"Advance past the end of sv2's first own segment $firstOwnSegmentEnd") {
        advanceHourlyTo(firstOwnSegmentEnd.plus(Duration.ofHours(1)))
      }

      clue(
        "sv2 commits its own update segments from its first own segment start, equal to sv1's"
      ) {
        eventually(timeUntilSuccess = 2.minutes) {
          val sv2Own = ownUpdatesIn(bucket("sv2Scan", "committed"))
          val sv1Own = ownUpdatesIn(bucket("sv1Scan", "committed"))
          val sv1OwnStaging = ownUpdatesIn(bucket("sv1Scan", "staging"))
          val notCommittedEquallyBySv1 = sv2Own.filter { case (key, checksum) =>
            !sv1Own.get(key).contains(checksum)
          }
          withClue(
            s"sv2 committed ${sv2Own.keys.toSeq.sorted}, sv1 committed ${sv1Own.keys.toSeq.sorted}, " +
              s"sv1 staging ${sv1OwnStaging.keys.toSeq.sorted}; "
          ) {
            sv2Own should not be empty
            notCommittedEquallyBySv1 shouldBe empty
          }
        }
      }

      clue(
        "sv2 writes no update segment that starts before and ends after its first own segment start"
      ) {
        val crossing = stagedOrCommittedBySv2.keys.filter { key =>
          val (start, end) = folderRange(key)
          !isSnapshot(key) && start < firstOwnSegmentStart && end > firstOwnSegmentStart
        }
        crossing shouldBe empty
      }

      clue(
        s"sv2 loads the update history up to its history start ${sv2HistoryStart.recordTime} " +
          "from bulk storage, equal to sv1's"
      ) {
        eventually() {
          val sv1Updates = encodedUpdatesUpTo(sv1ScanBackend, sv2HistoryStart.recordTime)
          sv1Updates should not be empty withClue "sv1Updates"
          encodedUpdatesUpTo(sv2ScanBackend, sv2HistoryStart.recordTime) shouldBe sv1Updates
        }
      }

      clue("sv2 records its update history load as complete") {
        eventually() {
          sv2UpdateHistoryLoaded shouldBe true
        }
      }

      val sv2OwnWhenLoaded = ownUpdatesIn(bucket("sv2Scan", "committed"))
      val nextSegmentEnd = scanStorageConfigV1.computeBulkSnapshotTimeAfter(firstOwnSegmentEnd)

      clue(s"Advance past the end of sv2's next segment $nextSegmentEnd") {
        advanceHourlyTo(nextSegmentEnd.plus(Duration.ofHours(1)))
      }

      clue("sv2 commits further own segments, and keeps those committed before") {
        eventually() {
          val sv2Own = ownUpdatesIn(bucket("sv2Scan", "committed"))
          sv2Own.keySet should not be sv2OwnWhenLoaded.keySet
          sv2Own.view.filterKeys(sv2OwnWhenLoaded.contains).toMap shouldBe sv2OwnWhenLoaded
        }
      }

      clue(
        s"sv2 builds its ACS snapshots from genesis out of the loaded update history, at the same record times and with the same contracts as sv1's up to $firstOwnSegmentEnd"
      ) {
        eventually(timeUntilSuccess = 2.minutes) {
          val sv1Times = snapshotTimesUpTo(sv1ScanBackend, firstOwnSegmentEnd)
          sv1Times.lastOption shouldBe Some(firstOwnSegmentEnd)
          snapshotTimesUpTo(sv2ScanBackend, firstOwnSegmentEnd) shouldBe sv1Times
          forAll(sv1Times) { time =>
            val sv1Acs = acsAt(sv1ScanBackend, time)
            sv1Acs should not be empty
            acsAt(sv2ScanBackend, time) shouldBe sv1Acs
          }
        }
      }
  }

  private def migrationId(scan: ScanAppBackendReference): Long =
    scan.appState.automation.updateHistory.domainMigrationId

  private def snapshotTimesUpTo(
      scan: ScanAppBackendReference,
      upTo: CantonTimestamp,
  ): Seq[CantonTimestamp] =
    Seq.unfold(CantonTimestamp.MinValue) { after =>
      scan
        .getDateOfFirstSnapshotAfter(after, migrationId(scan))
        .map(time => CantonTimestamp.assertFromInstant(time.toInstant))
        .filter(_ <= upTo)
        .map(time => (time, time))
    }

  private def acsAt(scan: ScanAppBackendReference, time: CantonTimestamp) = {
    val fromTheFirstPage: Option[Option[String]] = Some(None)
    Seq
      .unfold(fromTheFirstPage) {
        case None => None
        case Some(after) =>
          val page = scan
            .getAcsSnapshotAtV2(
              time,
              migrationId(scan),
              after = after,
              pageSize = 1000,
              damlValueEncoding = Some(ScanStorageConfig.Encoding.ProtobufJson.damlValueEncoding),
            )
            .getOrElse(fail(s"${scan.name} has no ACS snapshot at $time"))
          Some((page.createdEvents, page.nextPageToken.map(Option(_))))
      }
      .flatten
  }

  /** The updates of a Scan up to and including `recordTime`, encoded as bulk
    * storage encodes them, which leaves out what differs between participants.
    */
  // TODO(#8799): read through the update history API once sv2 serves it
  private def encodedUpdatesUpTo(scan: ScanAppBackendReference, recordTime: CantonTimestamp) = {
    scan.appState.automation.updateHistory
      .getAllUpdates(None, PageLimit.tryCreate(1000))
      .futureValue
      .filter(_.update.update.recordTime <= recordTime)
      .map(
        ScanHttpEncodings.encodeUpdateV2(
          _,
          ScanStorageConfig.Encoding.ProtobufJson.damlValueEncoding,
          ScanHttpEncodings.V1,
        )
      )
  }
}
