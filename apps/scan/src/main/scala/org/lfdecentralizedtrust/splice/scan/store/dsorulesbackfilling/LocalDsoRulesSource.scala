// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.store.dsorulesbackfilling

import com.daml.ledger.javaapi.data.Transaction
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.logging.{NamedLoggerFactory, NamedLogging}
import com.digitalasset.canton.tracing.TraceContext
import com.digitalasset.canton.topology.PartyId
import org.lfdecentralizedtrust.splice.environment.ledger.api.TransactionTreeUpdate
import org.lfdecentralizedtrust.splice.scan.store.backfilling.FoundingSvHistory
import org.lfdecentralizedtrust.splice.scan.store.backfilling.FoundingSvHistory.{
  FromGenesis,
  HistoryStart,
  NotFromGenesis,
  NotIngested,
}
import org.lfdecentralizedtrust.splice.scan.store.db.DbDsoRulesStore
import org.lfdecentralizedtrust.splice.store.{PageLimit, UpdateHistory}

import scala.concurrent.{ExecutionContext, Future}

/** Where [[DsoRulesStoreBackfilling]] reads the DsoRules from on a Scan that has them itself:
  * the update history of this Scan, if that is complete.
  */
trait LocalDsoRulesSource {
  import LocalDsoRulesSource.*

  /** What is known about the update history, or `None` if it is not ready yet. */
  def history()(implicit tc: TraceContext): Future[Option[LocalHistory]]

  /** The transactions that created a DsoRules in a window of the history that ends strictly before
    * `before`, newest first, and where the window starts. Fewer transactions than `count` mean that all
    * that were created in the window are returned.
    */
  def transactionsBefore(history: CompleteHistory, before: CantonTimestamp, count: Int)(implicit
      tc: TraceContext
  ): Future[Page]

  /** The import updates of the DsoRules, rewritten like the update history serves them to peers. */
  def importTransactions()(implicit tc: TraceContext): Future[Seq[Transaction]]
}

object LocalDsoRulesSource {

  sealed trait LocalHistory extends Product with Serializable

  /** The update history has everything since the start of the network: the backfilling of the update
    * history from peers completed, and its first update is still the founding transaction of the network.
    *
    * @param ingestedUpTo up to where it has ingested, if it has ingested anything since the app started
    */
  final case class Complete(history: CompleteHistory, ingestedUpTo: Option[CantonTimestamp])
      extends LocalHistory

  /** The backfilling of the update history did not complete, e.g., because it is in progress, because
    * the update history is loaded from bulk storage instead. It may have everything anyway on the Scan of
    * the founding SV, see [[FoundingSvHistory.choose]].
    */
  final case class Incomplete(start: HistoryStart) extends LocalHistory

  /** The backfilling of the update history from peers completed, but its first update is not the founding
    * transaction of the network anymore, e.g., because the update history was pruned afterwards. The DsoRules
    * from before that update are only available from peers.
    */
  case object Truncated extends LocalHistory

  /** @param firstRecordTime the record time of the first update that is not an import update */
  final case class CompleteHistory(firstRecordTime: CantonTimestamp)

  /** @param coveredDownTo every DsoRules that was created at or after this record time and before the requested one
    *                      is in `transactions`
    */
  final case class Page(transactions: Seq[Transaction], coveredDownTo: CantonTimestamp)

  /** What the update history has, given whether its backfilling completed and where it starts, or `None` if
    * it has not ingested anything yet.
    */
  def localHistory(backfillingComplete: Boolean, start: HistoryStart): Option[LocalHistory] =
    start match {
      case NotIngested if backfillingComplete => None
      case NotFromGenesis if backfillingComplete => Some(Truncated)
      case FromGenesis(_, _, foundingRecordTime, ingestedUpTo) if backfillingComplete =>
        Some(Complete(CompleteHistory(foundingRecordTime), ingestedUpTo))
      case _ => Some(Incomplete(start))
    }
}

class UpdateHistoryDsoRulesSource(
    updateHistory: UpdateHistory,
    dsoParty: PartyId,
    // How much of the partitioned update history to read at once: it has no index on the template.
    window: java.time.Duration,
    override protected val loggerFactory: NamedLoggerFactory,
)(implicit ec: ExecutionContext)
    extends LocalDsoRulesSource
    with NamedLogging {
  import LocalDsoRulesSource.*

  override def history()(implicit tc: TraceContext): Future[Option[LocalHistory]] =
    if (!updateHistory.isReady) Future.successful(None)
    else
      for {
        state <- updateHistory.getBackfillingState()
        // The DsoRules are read by record time, across migration ids, so the founding transaction can be in any
        start <- FoundingSvHistory.historyStart(updateHistory, dsoParty)
      } yield localHistory(state == UpdateHistory.BackfillingState.Complete, start)

  override def transactionsBefore(
      history: CompleteHistory,
      before: CantonTimestamp,
      count: Int,
  )(implicit tc: TraceContext): Future[Page] = {
    val windowStart = updateHistory.lastLegacyRecordTime match {
      // The legacy tables have an index on the template: read the rest of them at once
      case Some(lastLegacy) if before <= lastLegacy.immediateSuccessor => history.firstRecordTime
      case lastLegacy =>
        (Seq(before.minus(window), history.firstRecordTime) ++
          lastLegacy.map(_.immediateSuccessor)).maxOption.getOrElse(history.firstRecordTime)
    }
    updateHistory
      .getUpdatesCreating(
        DbDsoRulesStore.dsoRulesName,
        windowStart,
        before,
        PageLimit.tryCreate(count),
      )
      .map { updates =>
        val oldest = updates.map(_.update.update.recordTime).minOption
        Page(
          transactions =
            updates.map(_.update.update).collect { case TransactionTreeUpdate(tx) => tx },
          // A full page might not reach the start of the window
          coveredDownTo =
            if (updates.sizeIs >= count) oldest.getOrElse(windowStart) else windowStart,
        )
      }
  }

  override def importTransactions()(implicit tc: TraceContext): Future[Seq[Transaction]] =
    updateHistory
      .getImportUpdatesCreating(DbDsoRulesStore.dsoRulesName)
      .map(_.map(_.update.update).collect { case TransactionTreeUpdate(tx) => tx })
}
