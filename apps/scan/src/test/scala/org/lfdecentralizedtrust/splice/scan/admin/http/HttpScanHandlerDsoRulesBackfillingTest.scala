// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.admin.http

import com.digitalasset.canton.BaseTest
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.logging.NamedLoggerFactory
import com.digitalasset.canton.time.Clock
import com.digitalasset.canton.topology.{PartyId, SynchronizerId}
import com.digitalasset.canton.tracing.TraceContext
import io.circe.syntax.*
import io.grpc.{Status, StatusRuntimeException}
import org.apache.pekko.actor.ActorSystem
import org.lfdecentralizedtrust.splice.config.SpliceInstanceNamesConfig
import org.lfdecentralizedtrust.splice.environment.{
  PackageVersionSupport,
  ParticipantAdminConnection,
  SynchronizerNodeService,
}
import org.lfdecentralizedtrust.splice.http.v0.{definitions, scan as http}
import org.lfdecentralizedtrust.splice.http.v0.scan.ScanResource
import org.lfdecentralizedtrust.splice.scan.ScanSynchronizerNode
import org.lfdecentralizedtrust.splice.scan.admin.api.client.commands.HttpScanAppClient
import org.lfdecentralizedtrust.splice.scan.dso.DsoAnsResolver
import org.lfdecentralizedtrust.splice.scan.metrics.ScanHttpApiMetrics
import org.lfdecentralizedtrust.splice.scan.store.{
  AcsSnapshotStore,
  AppActivityStore,
  ScanEventStore,
  ScanStore,
}
import org.lfdecentralizedtrust.splice.scan.store.db.{
  DbDsoRulesStore,
  DbScanAppRewardsStore,
  DbVotesStore,
}
import org.lfdecentralizedtrust.splice.scan.store.db.DbDsoRulesStore.{
  DsoRulesBackfillCursor,
  HistoricalDsoRules,
  PayloadFormat,
}
import org.lfdecentralizedtrust.splice.store.{
  AppStoreWithIngestion,
  HistoricalVotesStore,
  MultiDomainAcsStore,
  PageLimit,
  UpdateHistory,
}
import org.lfdecentralizedtrust.splice.util.TemplateJsonDecoder
import org.scalatest.wordspec.AnyWordSpec

import java.time.{Instant, ZoneOffset}
import scala.concurrent.{ExecutionContext, ExecutionContextExecutor, Future}

class HttpScanHandlerDsoRulesBackfillingTest extends AnyWordSpec with BaseTest {

  implicit val ec: ExecutionContextExecutor = ExecutionContext.global
  implicit val actorSystem: ActorSystem = ActorSystem("HttpScanHandlerDsoRulesBackfillingTest")
  implicit val tc: TraceContext = TraceContext.empty

  private val recordTime = CantonTimestamp.assertFromInstant(Instant.parse("2026-01-02T03:04:05Z"))
  private val before = recordTime.plusSeconds(1)

  private val synchronizerId = SynchronizerId.tryFromString("sync::1220")

  // With a field that the codegen of this app does not know, as if stored by a newer version of the app
  private val storedJson =
    io.circe.Json.obj(
      "dso" -> "dso::1220".asJson,
      "epoch" -> "3".asJson,
      "fieldFromTheFuture" -> "value".asJson,
    )

  private def storedDsoRules(
      at: CantonTimestamp = recordTime,
      contractId: String = "00dsorules",
      format: PayloadFormat = PayloadFormat.Transcode,
      error: Option[String] = None,
  ) = HistoricalDsoRules(
    recordTime = at,
    synchronizerId = "sync::1220",
    updateId = "update-1",
    eventNumber = 0,
    contractId = contractId,
    packageId = "package",
    payloadFormat = format,
    payload = storedJson.noSpaces,
    error = error,
  )

  private def handler(
      backfillingComplete: Boolean,
      rows: Seq[HistoricalDsoRules] = Seq.empty,
      ingestedUntil: Option[CantonTimestamp] = Some(before),
  ): (HttpScanHandler, DbDsoRulesStore) = {
    val scanStore = mock[ScanStore]
    val acsStore = mock[MultiDomainAcsStore]
    when(scanStore.multiDomainAcsStore).thenReturn(acsStore)
    when(acsStore.synchronizerId).thenReturn(synchronizerId)
    when(acsStore.lastIngestedRecordTimes)
      .thenReturn(ingestedUntil.map(synchronizerId -> _).toList.toMap)
    val storeWithIngestion = mock[AppStoreWithIngestion[ScanStore]]
    when(storeWithIngestion.store).thenReturn(scanStore)

    val dsoRulesStore = mock[DbDsoRulesStore]
    when(dsoRulesStore.isBackfillingComplete()(any[TraceContext]))
      .thenReturn(Future.successful(backfillingComplete))
    when(
      dsoRulesStore.listBackfillPage(any[DsoRulesBackfillCursor], any[PageLimit])(
        any[TraceContext]
      )
    ).thenReturn(Future.successful(rows))

    val handler = new HttpScanHandler(
      svParty = PartyId.tryFromProtoPrimitive("sv::dummy"),
      svUserName = "sv-user",
      spliceInstanceNames = SpliceInstanceNamesConfig(
        networkName = "network",
        networkFaviconUrl = "https://example.invalid/favicon",
        amuletName = "amulet",
        amuletNameAcronym = "A",
        nameServiceName = "name-service",
        nameServiceNameAcronym = "NS",
      ),
      participantAdminConnection = mock[ParticipantAdminConnection],
      synchronizerNodeService = mock[SynchronizerNodeService[ScanSynchronizerNode]],
      storeWithIngestion = storeWithIngestion,
      updateHistory = mock[UpdateHistory],
      appRewardsStore = mock[DbScanAppRewardsStore],
      appActivityStore = mock[AppActivityStore],
      snapshotStore = mock[AcsSnapshotStore],
      eventStore = mock[ScanEventStore],
      historicalVotesStore = mock[HistoricalVotesStore],
      votesStore = mock[DbVotesStore],
      dsoRulesStore = dsoRulesStore,
      bulkStorage = None,
      scanApiMetrics = mock[ScanHttpApiMetrics],
      dsoAnsResolver = mock[DsoAnsResolver],
      miningRoundsCacheTimeToLiveOverride = None,
      enableForcedAcsSnapshots = false,
      clock = mock[Clock],
      loggerFactory = NamedLoggerFactory.root,
      packageVersionSupport = mock[PackageVersionSupport],
      bftSequencers = Seq.empty,
      initialRound = "0",
      externalTransactionHashThresholdTime = None,
      updateHistoryMaxPageSize = 100,
      publicUrlO = None,
      lsuRollForwardConfigO = None,
      perAcsSnapshotTablesEnabled = true,
    )
    (handler, dsoRulesStore)
  }

  private def request(cursor: DsoRulesBackfillCursor) =
    definitions.GetDsoRulesBeforeRequest(
      beforeRecordTime = cursor.recordTime.toInstant.atOffset(ZoneOffset.UTC),
      beforeEventNumber = cursor.eventNumber,
      beforeContractId = cursor.contractId,
      count = 10,
    )

  private def getDsoRulesBefore(
      h: HttpScanHandler,
      body: definitions.GetDsoRulesBeforeRequest = request(DsoRulesBackfillCursor(before, 0, "")),
  ) =
    h.getDsoRulesBefore(ScanResource.GetDsoRulesBeforeResponse)(body)(tc)

  private def assertGrpcError[A](f: => Future[A], expectedCode: Status.Code): Unit = {
    val ex = f.failed.futureValue
    ex shouldBe a[StatusRuntimeException]
    ex.asInstanceOf[StatusRuntimeException].getStatus.getCode shouldBe expectedCode
  }

  "getDsoRulesBackfillingStatus" should {

    "report the availability of the DsoRules" in {
      forAll(
        Table(
          ("backfilled", "ingested", "expected"),
          (false, false, definitions.BackfilledStoreAvailability.Backfilling),
          (false, true, definitions.BackfilledStoreAvailability.Backfilling),
          (true, false, definitions.BackfilledStoreAvailability.Ingesting),
          (true, true, definitions.BackfilledStoreAvailability.Available),
        )
      ) { (backfilled, ingested, expected) =>
        val (h, _) = handler(
          backfillingComplete = backfilled,
          ingestedUntil = Some(if (ingested) before else recordTime),
        )
        h.getDsoRulesBackfillingStatus(ScanResource.GetDsoRulesBackfillingStatusResponse)(
          before.toInstant.atOffset(ZoneOffset.UTC)
        )(tc)
          .futureValue shouldBe ScanResource.GetDsoRulesBackfillingStatusResponse.OK(
          definitions.GetDsoRulesBackfillingStatusResponse(expected)
        )
      }
    }
  }

  "getDsoRulesBefore" should {

    "serve the DsoRules, with the payload as stored" in {
      val (h, _) = handler(backfillingComplete = true, Seq(storedDsoRules()))
      inside(getDsoRulesBefore(h).futureValue) {
        case ScanResource.GetDsoRulesBeforeResponseOK(page) =>
          val served = page.dsoRules.loneElement
          served.recordTime.toInstant shouldBe recordTime.toInstant
          served.updateId shouldBe "update-1"
          served.contractId shouldBe "00dsorules"
          served.packageId shouldBe "package"
          served.payload shouldBe storedJson
      }
    }

    "fail until it holds all DsoRules before the cursor, without reading the store" in {
      forAll(Seq((false, Some(before)), (true, Some(recordTime)), (true, None))) {
        case (backfilled, ingestedUntil) =>
          val (h, dsoRulesStore) =
            handler(backfillingComplete = backfilled, Seq(storedDsoRules()), ingestedUntil)
          assertGrpcError(getDsoRulesBefore(h), Status.Code.FAILED_PRECONDITION)
          verify(dsoRulesStore, never).listBackfillPage(
            any[DsoRulesBackfillCursor],
            any[PageLimit],
          )(any[TraceContext])
      }
    }

    "fail for a DsoRules whose payload could not be encoded, instead of serving it" in {
      val (h, _) = handler(
        backfillingComplete = true,
        Seq(
          storedDsoRules(contractId = "00good"),
          storedDsoRules(
            contractId = "00broken",
            format = PayloadFormat.LedgerApiValue,
            error = Some("cannot encode"),
          ),
        ),
      )
      inside(getDsoRulesBefore(h).failed.futureValue) { case e: IllegalStateException =>
        e.getMessage should include("00broken")
        e.getMessage should include(PayloadFormat.LedgerApiValue.toString)
        e.getMessage should include("cannot encode")
      }
    }

    "serve the DsoRules imported with hard synchronizer migrations to a peer client over JSON" in {
      // The imported DsoRules have the minimum record time, and so has the cursor of the peer that reads them.
      val cursor = DsoRulesBackfillCursor(CantonTimestamp.MinValue, 0, "00b")
      val imported = storedDsoRules(at = CantonTimestamp.MinValue, contractId = "00a")
      val (h, dsoRulesStore) = handler(backfillingComplete = true, Seq(imported))

      val sentRequest = request(cursor).asJson.as[definitions.GetDsoRulesBeforeRequest].value
      val response = getDsoRulesBefore(h, sentRequest).futureValue

      verify(dsoRulesStore).listBackfillPage(eqTo(cursor), any[PageLimit])(any[TraceContext])
      inside(response) { case ScanResource.GetDsoRulesBeforeResponseOK(page) =>
        val received = page.asJson.as[definitions.GetDsoRulesBeforeResponse].value
        implicit val decoder: TemplateJsonDecoder = mock[TemplateJsonDecoder]
        HttpScanAppClient
          .GetDsoRulesBefore(cursor, 10)
          .handleOk()
          .apply(http.GetDsoRulesBeforeResponse.OK(received)) shouldBe Right(Seq(imported))
      }
    }
  }
}
