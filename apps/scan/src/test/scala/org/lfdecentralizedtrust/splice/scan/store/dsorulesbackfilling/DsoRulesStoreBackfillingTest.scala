// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.store.dsorulesbackfilling

import com.daml.ledger.api.v2.TraceContextOuterClass
import com.daml.ledger.javaapi.data.Transaction
import com.digitalasset.canton.config.NonNegativeFiniteDuration
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.data.CantonTimestamp.MinValue
import com.digitalasset.canton.topology.SynchronizerId
import com.digitalasset.canton.tracing.TraceContext
import com.google.protobuf.ByteString
import com.digitalasset.canton.{BaseTest, HasActorSystem, HasExecutionContext}
import org.apache.pekko.stream.scaladsl.Sink
import org.lfdecentralizedtrust.splice.scan.store.backfilling.FoundingSvHistory
import org.lfdecentralizedtrust.splice.scan.store.backfilling.FoundingSvHistory.{
  FromLocalHistory,
  FromPeers,
  Use,
  WaitFor,
}
import org.lfdecentralizedtrust.splice.scan.store.db.DbDsoRulesStore.{
  DsoRulesBackfillCursor,
  HistoricalDsoRules,
  PayloadFormat,
}
import org.lfdecentralizedtrust.splice.scan.store.dsorulesbackfilling.DsoRulesStoreBackfilling.*
import org.lfdecentralizedtrust.splice.scan.store.dsorulesbackfilling.LocalDsoRulesSource.{
  Complete,
  CompleteHistory,
  Incomplete,
  LocalHistory,
  Page,
  Truncated,
}
import org.scalatest.wordspec.AsyncWordSpec

import java.time.Instant
import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}
import scala.concurrent.Future
import scala.concurrent.duration.*
import scala.util.{Failure, Success, Try}

class DsoRulesStoreBackfillingTest
    extends AsyncWordSpec
    with BaseTest
    with HasExecutionContext
    with HasActorSystem {

  private def ts(seconds: Int): CantonTimestamp = CantonTimestamp.ofEpochSecond(seconds.toLong)

  private def cursor(seconds: Int): DsoRulesBackfillCursor =
    DsoRulesBackfillCursor(ts(seconds), 0, "")

  /** The backfilling only passes transactions on, so they only differ in what identifies them. */
  private def tx(seconds: Int): Transaction =
    new Transaction(
      s"update-$seconds",
      "",
      "",
      Instant.EPOCH,
      java.util.Collections.emptyList(),
      0L,
      "synchronizer",
      TraceContextOuterClass.TraceContext.getDefaultInstance,
      ts(seconds).toInstant,
      ByteString.EMPTY,
      0L,
    )

  private class FakeStore(
      firstIngested: Option[CantonTimestamp],
      initialCursor: Option[DsoRulesBackfillCursor] = None,
      initiallyComplete: Boolean = false,
      override val initialized: Future[Unit] = Future.unit,
  ) extends DsoRulesBackfillingStore {
    val cursorRef = new AtomicReference(initialCursor)
    val completions = new AtomicInteger(if (initiallyComplete) 1 else 0)
    val inserted =
      new AtomicReference(Vector.empty[(Seq[Transaction], DsoRulesBackfillCursor)])
    val insertedFromPeers =
      new AtomicReference(Vector.empty[(Seq[HistoricalDsoRules], DsoRulesBackfillCursor)])

    override def getFirstIngestedRecordTime()(implicit tc: TraceContext) =
      Future.successful(firstIngested)
    override def getBackfillingCursor()(implicit tc: TraceContext) =
      Future.successful(cursorRef.get())
    override def insertBackfilledDsoRules(
        transactions: Seq[Transaction],
        cursor: DsoRulesBackfillCursor,
    )(implicit tc: TraceContext) = {
      inserted.updateAndGet(_ :+ (transactions -> cursor))
      cursorRef.set(Some(cursor))
      Future.unit
    }
    override def insertPeerDsoRules(
        rows: Seq[HistoricalDsoRules],
        cursor: DsoRulesBackfillCursor,
    )(implicit tc: TraceContext) = {
      insertedFromPeers.updateAndGet(_ :+ (rows -> cursor))
      cursorRef.set(Some(cursor))
      Future.unit
    }
    override def isBackfillingComplete()(implicit tc: TraceContext) =
      Future.successful(completions.get() > 0)
    override def markBackfillingComplete()(implicit tc: TraceContext) = {
      completions.incrementAndGet()
      Future.unit
    }
  }

  private def complete(firstSeconds: Int, ingestedUpTo: Option[Int]): LocalHistory =
    Complete(CompleteHistory(ts(firstSeconds)), ingestedUpTo.map(ts))

  private val synchronizerId = SynchronizerId.tryFromString("synchronizer::id")

  private def fromGenesis(foundingSeconds: Int, ingestedUpTo: Option[Int]) =
    FoundingSvHistory.FromGenesis(0, synchronizerId, ts(foundingSeconds), ingestedUpTo.map(ts))

  private def incomplete(start: FoundingSvHistory.HistoryStart): LocalHistory = Incomplete(start)

  /** An update history that the DsoRules cannot be copied from, e.g., because it is loaded from bulk storage. */
  private val bulkLoaded = Some(incomplete(fromGenesis(10, ingestedUpTo = Some(100))))

  /** Answers `history` in order, staying at the last answer, the pages and the import updates in order.
    * `None` is an update history that is not ready.
    */
  private class ScriptedLocal(
      histories: Seq[Option[LocalHistory]],
      pages: Try[Page]*
  )(imports: Try[Seq[Transaction]] = Success(Seq.empty))
      extends LocalDsoRulesSource {
    private val remainingHistories = new AtomicReference(histories.toList)
    private val remainingPages = new AtomicReference(pages.toList)
    val calls = new AtomicReference(Vector.empty[(CantonTimestamp, Int)])
    val importCalls = new AtomicInteger(0)

    override def history()(implicit tc: TraceContext) =
      Future.successful(
        remainingHistories.getAndUpdate(h => if (h.sizeIs > 1) h.drop(1) else h).headOption.value
      )

    override def transactionsBefore(history: CompleteHistory, before: CantonTimestamp, count: Int)(
        implicit tc: TraceContext
    ) = {
      calls.updateAndGet(_ :+ (before -> count))
      remainingPages.getAndUpdate(_.drop(1)).headOption match {
        case Some(response) => Future.fromTry(response)
        case None => Future.failed(new IllegalStateException("no more pages scripted"))
      }
    }

    override def importTransactions()(implicit tc: TraceContext) = {
      importCalls.incrementAndGet()
      Future.fromTry(imports)
    }
  }

  /** Answers `dsoRulesBefore` in order with the given pages, and fails once they are used up. */
  private class ScriptedPeers(pages: Try[Seq[HistoricalDsoRules]]*) extends PeerDsoRulesSource {
    private val remaining = new AtomicReference(pages.toList)
    val calls = new AtomicReference(Vector.empty[(DsoRulesBackfillCursor, Int)])

    override def dsoRulesBefore(cursor: DsoRulesBackfillCursor, count: Int)(implicit
        tc: TraceContext
    ) = {
      calls.updateAndGet(_ :+ (cursor -> count))
      remaining.getAndUpdate(_.drop(1)).headOption match {
        case Some(response) => Future.fromTry(response)
        case None => Future.failed(new IllegalStateException("no more peer pages scripted"))
      }
    }
  }

  private val noPeers = new ScriptedPeers()

  private def peerRow(seconds: Int, eventNumber: Int = 0, contractId: String = "") =
    HistoricalDsoRules(
      ts(seconds),
      "synchronizer",
      s"update-$seconds",
      eventNumber,
      if (contractId.isEmpty) s"dso-rules-$seconds-$eventNumber" else contractId,
      "package",
      PayloadFormat.Transcode,
      "{}",
      None,
    )

  private def page(coveredDownToSeconds: Int, transactions: Transaction*) =
    Success(Page(transactions, ts(coveredDownToSeconds)))

  private def service(
      store: FakeStore,
      local: LocalDsoRulesSource,
      peers: PeerDsoRulesSource = noPeers,
      isFoundingSv: Boolean = false,
  ) =
    new DsoRulesStoreBackfilling(
      NonNegativeFiniteDuration.ofMillis(10),
      2,
      isFoundingSv,
      NonNegativeFiniteDuration.ofSeconds(1000),
      local,
      peers,
      store,
      loggerFactory,
    )

  "DsoRulesStoreBackfilling" should {

    "copy from the update history window by window, then the import updates" in {
      val store = new FakeStore(Some(ts(100)))
      val local = new ScriptedLocal(
        Seq(Some(complete(10, ingestedUpTo = Some(100)))),
        page(60, tx(90), tx(70)),
        // A window without DsoRules still moves the cursor
        page(10),
      )(Success(Seq(tx(0))))
      service(store, local).mksrc().runWith(Sink.seq).map { steps =>
        steps shouldBe Seq(
          Started(cursor(100)),
          LocalPageBackfilled(2, cursor(60)),
          LocalPageBackfilled(0, cursor(10)),
          Completed,
        )
        local.calls.get() shouldBe Vector(ts(100) -> 2, ts(60) -> 2)
        store.inserted.get().map { case (txs, c) => (txs.map(_.getUpdateId), c) } shouldBe Vector(
          (Seq("update-90", "update-70"), cursor(60)),
          (Seq.empty, cursor(10)),
          (Seq("update-0"), DsoRulesBackfillCursor(CantonTimestamp.MinValue, 0, "")),
        )
        store.completions.get() shouldBe 1
      }
    }

    "only read the import updates if the update history has nothing before the DsoRules store started" in {
      val store = new FakeStore(Some(ts(100)))
      val local = new ScriptedLocal(Seq(Some(complete(100, ingestedUpTo = Some(100)))))()
      service(store, local).mksrc().runWith(Sink.seq).map { steps =>
        steps shouldBe Seq(Started(cursor(100)), Completed)
        local.calls.get() shouldBe empty
        local.importCalls.get() shouldBe 1
        store.completions.get() shouldBe 1
      }
    }

    "wait until the DsoRules store has ingested a transaction" in {
      val store = new FakeStore(None)
      val local = new ScriptedLocal(Seq(Some(complete(10, ingestedUpTo = Some(100)))))()
      service(store, local)
        .mksrc()
        .take(2)
        .runWith(Sink.seq)
        .map { steps =>
          steps shouldBe Seq(WaitingForLiveIngestion, WaitingForLiveIngestion)
          store.completions.get() shouldBe 0
          local.calls.get() shouldBe empty
        }
    }

    "wait until the update history has ingested up to where the DsoRules store started" in {
      val store = new FakeStore(Some(ts(100)))
      val local = new ScriptedLocal(
        Seq(
          None,
          Some(complete(10, ingestedUpTo = None)),
          Some(complete(10, ingestedUpTo = Some(99))),
          Some(complete(10, ingestedUpTo = Some(100))),
        ),
        page(10),
      )()
      service(store, local).mksrc().runWith(Sink.seq).map { steps =>
        steps shouldBe Seq(
          WaitingForUpdateHistory,
          WaitingForUpdateHistory,
          WaitingForUpdateHistory,
          Started(cursor(100)),
          LocalPageBackfilled(0, cursor(10)),
          Completed,
        )
      }
    }

    "copy from the update history of the founding SV if that starts with the founding transaction" in {
      val store = new FakeStore(Some(ts(100)))
      val local = new ScriptedLocal(
        Seq(Some(incomplete(fromGenesis(10, ingestedUpTo = Some(100))))),
        page(10, tx(30)),
      )()
      service(store, local, isFoundingSv = true).mksrc().runWith(Sink.seq).map { steps =>
        steps shouldBe Seq(Started(cursor(100)), LocalPageBackfilled(1, cursor(10)), Completed)
        store.completions.get() shouldBe 1
      }
    }

    "backfill from peers page by page if the update history does not have all DsoRules" in {
      val store = new FakeStore(Some(ts(100)))
      val local = new ScriptedLocal(Seq(bulkLoaded))()
      // The DsoRules imported with hard synchronizer migrations have the same record time and event number
      val imported =
        Seq("b", "a").map(cid => peerRow(0, contractId = cid).copy(recordTime = MinValue))
      val peers = new ScriptedPeers(
        Success(Seq(peerRow(90), peerRow(70, eventNumber = 1), peerRow(70))),
        Success(Seq(peerRow(30)) ++ imported),
        Success(Seq.empty),
      )
      service(store, local, peers).mksrc().runWith(Sink.seq).map { steps =>
        val at70 = DsoRulesBackfillCursor(ts(70), 0, "dso-rules-70-0")
        val atImport = DsoRulesBackfillCursor(MinValue, 0, "a")
        steps shouldBe Seq(
          Started(cursor(100)),
          PeerPageBackfilled(3, at70),
          PeerPageBackfilled(3, atImport),
          Completed,
        )
        peers.calls.get() shouldBe Vector(cursor(100) -> 2, at70 -> 2, atImport -> 2)
        store.insertedFromPeers.get().map(_._2) shouldBe Vector(at70, atImport)
        store.completions.get() shouldBe 1
        local.calls.get() shouldBe empty
        local.importCalls.get() shouldBe 0
      }
    }

    "retry from the persisted cursor if peers cannot serve the page yet" in {
      val store = new FakeStore(Some(ts(100)))
      val local = new ScriptedLocal(Seq(bulkLoaded))()
      val peers = new ScriptedPeers(
        Failure(new IllegalStateException("not enough peers have the data yet")),
        Success(Seq(peerRow(90))),
        Success(Seq.empty),
      )
      service(store, local, peers).mksrc().runWith(Sink.seq).map { steps =>
        val at90 = DsoRulesBackfillCursor(ts(90), 0, "dso-rules-90-0")
        steps shouldBe Seq(
          Started(cursor(100)),
          WaitingForPeers(cursor(100)),
          Started(cursor(100)),
          PeerPageBackfilled(1, at90),
          Completed,
        )
        peers.calls.get().map(_._1) shouldBe Vector(cursor(100), cursor(100), at90)
      }
    }

    "switch to the update history once it is complete, reading the record time of the peer cursor again" in {
      val store = new FakeStore(Some(ts(100)))
      val local = new ScriptedLocal(
        Seq(bulkLoaded, Some(complete(10, ingestedUpTo = Some(100)))),
        page(10, tx(60)),
      )(Success(Seq(tx(0))))
      val peers = new ScriptedPeers(
        Success(Seq(peerRow(60, eventNumber = 1))),
        Failure(new IllegalStateException("peers are unavailable")),
      )
      service(store, local, peers).mksrc().runWith(Sink.seq).map { steps =>
        val at60 = DsoRulesBackfillCursor(ts(60), 1, "dso-rules-60-1")
        steps shouldBe Seq(
          Started(cursor(100)),
          PeerPageBackfilled(1, at60),
          WaitingForPeers(at60),
          Resumed(at60),
          LocalPageBackfilled(1, cursor(10)),
          Completed,
        )
        // The DsoRules created at the same record time before the peer cursor are not skipped
        local.calls.get() shouldBe Vector(ts(60).immediateSuccessor -> 2)
        store.completions.get() shouldBe 1
      }
    }

    "backfill from peers if the update history no longer starts with the founding transaction" in {
      Future
        .traverse(Seq(false, true)) { isFoundingSv =>
          val store = new FakeStore(Some(ts(100)))
          val local = new ScriptedLocal(Seq(Some(Truncated)))()
          val peers = new ScriptedPeers(Success(Seq(peerRow(30))), Success(Seq.empty))
          service(store, local, peers, isFoundingSv).mksrc().runWith(Sink.seq).map { steps =>
            val at30 = DsoRulesBackfillCursor(ts(30), 0, "dso-rules-30-0")
            steps shouldBe Seq(Started(cursor(100)), PeerPageBackfilled(1, at30), Completed)
            store.completions.get() shouldBe 1
            local.calls.get() shouldBe empty
            local.importCalls.get() shouldBe 0
          }
        }
        .map(_ => succeed)
    }

    "resume from the persisted cursor" in {
      val store = new FakeStore(Some(ts(100)), initialCursor = Some(cursor(60)))
      val local = new ScriptedLocal(
        Seq(Some(complete(10, ingestedUpTo = Some(100)))),
        page(10, tx(30)),
      )()
      service(store, local).mksrc().runWith(Sink.seq).map { steps =>
        steps shouldBe Seq(Resumed(cursor(60)), LocalPageBackfilled(1, cursor(10)), Completed)
        local.calls.get() shouldBe Vector(ts(60) -> 2)
      }
    }

    "read the import updates again if it was stopped after the last window" in {
      val store = new FakeStore(Some(ts(100)), initialCursor = Some(cursor(10)))
      val local = new ScriptedLocal(Seq(Some(complete(10, ingestedUpTo = Some(100)))))(
        Success(Seq(tx(0)))
      )
      service(store, local).mksrc().runWith(Sink.seq).map { steps =>
        steps shouldBe Seq(Resumed(cursor(10)), Completed)
        local.calls.get() shouldBe empty
        store.completions.get() shouldBe 1
      }
    }

    "retry from the persisted cursor if reading the update history fails" in {
      val store = new FakeStore(Some(ts(100)))
      val local = new ScriptedLocal(
        Seq(Some(complete(10, ingestedUpTo = Some(100)))),
        page(60, tx(90)),
        Failure(new IllegalStateException("update history is unavailable")),
        page(10),
      )()
      service(store, local).mksrc().runWith(Sink.seq).map { steps =>
        steps shouldBe Seq(
          Started(cursor(100)),
          LocalPageBackfilled(1, cursor(60)),
          WaitingForUpdateHistory,
          Resumed(cursor(60)),
          LocalPageBackfilled(0, cursor(10)),
          Completed,
        )
        local.calls.get().map(_._1) shouldBe Vector(ts(100), ts(60), ts(60))
      }
    }

    "do nothing if backfilling is complete already" in {
      val store = new FakeStore(Some(ts(100)), initiallyComplete = true)
      val local = new ScriptedLocal(Seq(Some(complete(10, ingestedUpTo = Some(100)))))()
      service(store, local).mksrc().runWith(Sink.seq).map { steps =>
        steps shouldBe empty
        local.calls.get() shouldBe empty
        local.importCalls.get() shouldBe 0
      }
    }

    "keep the service stream open after completion, so the retrying service does not restart it" in {
      val store = new FakeStore(Some(ts(100)))
      val local = new ScriptedLocal(Seq(bulkLoaded))()
      service(store, local, new ScriptedPeers(Success(Seq.empty)))
        .serviceSource()
        .completionTimeout(300.millis)
        .runWith(Sink.ignore)
        .failed
        .map { failure =>
          failure shouldBe a[java.util.concurrent.TimeoutException]
          store.completions.get() shouldBe 1
        }
    }
  }

  "DsoRulesStoreBackfilling.chooseSource" should {
    val firstIngested = ts(100)
    val maxLocalHistory = NonNegativeFiniteDuration.ofSeconds(90)

    def choose(isFoundingSv: Boolean, history: LocalHistory) =
      DsoRulesStoreBackfilling.chooseSource(isFoundingSv, history, firstIngested, maxLocalHistory)

    "use the update history if its backfilling completed, also of an SV that did not found the network" in {
      forEvery(Seq(true, false)) { isFoundingSv =>
        // However long ago the network started
        inside(choose(isFoundingSv, complete(0, ingestedUpTo = Some(200)))) { case Use(source, _) =>
          source shouldBe FromLocalHistory(CompleteHistory(ts(0)))
        }
      }
    }

    "wait until a complete update history has ingested up to where the DsoRules store started" in {
      forEvery(Seq(None, Some(99))) { ingestedUpTo =>
        choose(isFoundingSv = false, complete(0, ingestedUpTo)) shouldBe a[WaitFor]
      }
    }

    "use the update history of the founding SV like the votes store does" in {
      inside(choose(isFoundingSv = true, incomplete(fromGenesis(10, ingestedUpTo = Some(100))))) {
        case Use(source, _) => source shouldBe FromLocalHistory(CompleteHistory(ts(10)))
      }
      inside(choose(isFoundingSv = true, incomplete(fromGenesis(9, ingestedUpTo = Some(100))))) {
        case Use(source, _) => source shouldBe FromPeers
      }
      choose(isFoundingSv = true, incomplete(fromGenesis(10, ingestedUpTo = Some(99)))) shouldBe a[
        WaitFor
      ]
    }

    "use peers if the backfilling of the update history did not complete on an SV that did not found the network" in {
      forEvery(
        Seq(
          FoundingSvHistory.NotIngested,
          FoundingSvHistory.NotFromGenesis,
          // E.g., a prefix of the history that is loaded from bulk storage, with a gap after it
          fromGenesis(10, ingestedUpTo = Some(100)),
        )
      ) { start =>
        inside(choose(isFoundingSv = false, incomplete(start))) { case Use(source, _) =>
          source shouldBe FromPeers
        }
      }
    }
  }

  "LocalDsoRulesSource.localHistory" should {
    import LocalDsoRulesSource.localHistory

    "use a completely backfilled update history only if it starts with the founding transaction" in {
      localHistory(backfillingComplete = true, fromGenesis(10, ingestedUpTo = Some(100))) shouldBe
        Some(complete(10, ingestedUpTo = Some(100)))
      localHistory(backfillingComplete = true, FoundingSvHistory.NotFromGenesis) shouldBe
        Some(Truncated)
      localHistory(backfillingComplete = true, FoundingSvHistory.NotIngested) shouldBe None
    }

    "leave the update history of an incomplete backfilling to the founding SV check" in {
      val starts = Seq(
        fromGenesis(10, ingestedUpTo = Some(100)),
        FoundingSvHistory.NotFromGenesis,
        FoundingSvHistory.NotIngested,
      )
      starts.map(localHistory(backfillingComplete = false, _)) shouldBe starts.map(start =>
        Some(incomplete(start))
      )
    }
  }
}
