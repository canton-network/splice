// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.store.dsorulesbackfilling

import com.daml.ledger.javaapi.data.Transaction
import com.digitalasset.canton.data.CantonTimestamp
import org.lfdecentralizedtrust.splice.environment.ledger.api.TransactionTreeUpdate
import org.lfdecentralizedtrust.splice.scan.store.db.DsoRulesFixtures
import org.lfdecentralizedtrust.splice.scan.store.dsorulesbackfilling.LocalDsoRulesSource.CompleteHistory
import org.lfdecentralizedtrust.splice.store.{UpdateHistory, UpdateHistoryTestBase}

import java.time.Duration
import scala.concurrent.Future

class UpdateHistoryDsoRulesSourceTest extends UpdateHistoryTestBase with DsoRulesFixtures {

  // time(i) is i milliseconds after the start of the test
  private def source(store: UpdateHistory, window: Duration = Duration.ofMillis(10)) =
    new UpdateHistoryDsoRulesSource(store, dsoParty, window, loggerFactory)

  /** Ingests one update at `at` that creates a DsoRules for each of the epochs. */
  private def createDsoRules(
      store: UpdateHistory,
      offset: Int,
      at: CantonTimestamp,
      epochs: Long*
  ): Future[Transaction] = {
    val tx = mkTx(
      validOffset(offset),
      epochs.map(epoch => toCreatedEvent(dsoRules(epoch), Seq(dsoParty))),
      domain1,
      effectiveAt = at.toInstant,
      recordTime = at.toInstant,
    )
    store.testIngestionSink.ingestUpdate(domain1, TransactionTreeUpdate(tx)).map(_ => tx)
  }

  /** Reads the pages from `before` down to the first update of the history, like the backfilling does,
    * as the update ids of each page and where it is covered down to.
    */
  private def walk(
      source: UpdateHistoryDsoRulesSource,
      history: CompleteHistory,
      before: CantonTimestamp,
      count: Int,
  ): Future[Seq[(Seq[String], CantonTimestamp)]] =
    if (before <= history.firstRecordTime) Future.successful(Seq.empty)
    else
      source.transactionsBefore(history, before, count).flatMap { page =>
        page.coveredDownTo should be < before
        walk(source, history, page.coveredDownTo, count).map(
          (page.transactions.map(_.getUpdateId), page.coveredDownTo) +: _
        )
      }

  "UpdateHistoryDsoRulesSource.transactionsBefore" should {

    "read the partitioned update history one window at a time, down to its first update" in {
      val store = mkStore()
      for {
        _ <- initStore(store)
        tx5 <- createDsoRules(store, 1, time(5), 1)
        tx15 <- createDsoRules(store, 2, time(15), 2)
        tx25 <- createDsoRules(store, 3, time(25), 3)
        pages <- walk(source(store), CompleteHistory(time(2)), time(30), count = 10)
      } yield pages shouldBe Seq(
        Seq(tx25.getUpdateId) -> time(20),
        Seq(tx15.getUpdateId) -> time(10),
        // The last window ends at the first update of the history
        Seq(tx5.getUpdateId) -> time(2),
      )
    }

    "end a page that is full at its oldest update, and continue below it" in {
      val store = mkStore()
      for {
        _ <- initStore(store)
        tx21 <- createDsoRules(store, 1, time(21), 1)
        // One update that creates two DsoRules counts once towards the page size
        tx22 <- createDsoRules(store, 2, time(22), 2, 3)
        tx23 <- createDsoRules(store, 3, time(23), 4)
        firstPage <- source(store).transactionsBefore(CompleteHistory(time(20)), time(30), 2)
        pages <- walk(source(store), CompleteHistory(time(20)), time(30), count = 2)
      } yield {
        firstPage.transactions.map(_.getEventsById.size) shouldBe Seq(1, 2)
        pages shouldBe Seq(
          Seq(tx23, tx22).map(_.getUpdateId) -> time(22),
          Seq(tx21.getUpdateId) -> time(20),
        )
      }
    }

    "read the partitioned tables down to the cutover, and then the rest of the legacy tables at once" in {
      val store = mkStore()
      for {
        _ <- initStore(store)
        // Further apart than one window
        tx2 <- createDsoRules(store, 1, time(2), 1)
        tx40 <- createDsoRules(store, 2, time(40), 2)
        tx60 <- createDsoRules(store, 3, time(60), 3)
        _ <- moveToLegacyTables(store.historyId, time(50))
        _ <- forgetLastLegacyRecordTime(store.historyId)
        legacyStore = mkStore()
        pages <- walk(source(legacyStore), CompleteHistory(time(2)), time(61), count = 10)
      } yield {
        legacyStore.lastLegacyRecordTime shouldBe Some(time(40))
        pages shouldBe Seq(
          Seq(tx60.getUpdateId) -> time(51),
          Seq.empty -> time(41),
          // The window that would reach into the legacy tables ends at the cutover
          Seq.empty -> time(40).immediateSuccessor,
          Seq(tx40, tx2).map(_.getUpdateId) -> time(2),
        )
      }
    }
  }

  "UpdateHistoryDsoRulesSource.importTransactions" should {

    "return each imported DsoRules as its own update" in {
      val store1 = mkStore(domainMigrationId = migration1)
      val store2 = mkStore(domainMigrationId = migration2)
      for {
        _ <- initStore(store1)
        _ <- createDsoRules(store1, 1, time(1), 1)
        _ <- initStore(store2)
        // Import updates have the minimum record time, one of them imports two DsoRules
        _ <- createDsoRules(store2, 1, importUpdateRecordTime, 2, 3)
        _ <- createDsoRules(store2, 2, time(2), 4)
        imports <- source(store2).importTransactions()
      } yield {
        imports.map(_.getEventsById.size) shouldBe Seq(1, 1)
        // The update id of a rewritten import update is the contract id
        imports.map(_.getUpdateId) shouldBe imports.map(
          _.getEventsById.values.iterator.next().getContractId
        )
      }
    }
  }
}
