// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.scan.store.dsorulesbackfilling

import com.daml.ledger.javaapi.data.Transaction
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.tracing.TraceContext
import org.lfdecentralizedtrust.splice.scan.store.db.DbDsoRulesStore.{
  DsoRulesBackfillCursor,
  HistoricalDsoRules,
}

import scala.concurrent.Future

/** What [[DsoRulesStoreBackfilling]] needs from the DsoRules store. */
trait DsoRulesBackfillingStore {

  /** Completes once the store is ready to be backfilled. Backfilling must not read any of the
    * state below before it does: a reset of the store clears that state, and backfilling that
    * read it first would see the store as complete and stop.
    */
  def initialized: Future[Unit]

  /** The record time of the first transaction that the ingestion of the DsoRules store has seen.
    * DsoRules created before that time have to be backfilled.
    */
  def getFirstIngestedRecordTime()(implicit tc: TraceContext): Future[Option[CantonTimestamp]]

  /** Where backfilling should resume from, or `None` if it has not started yet. */
  def getBackfillingCursor()(implicit tc: TraceContext): Future[Option[DsoRulesBackfillCursor]]

  /** Inserts the DsoRules that were created in `transactions`, the same as the ingestion would have,
    * and persists `cursor` in the same transaction, so that backfilling never skips a page.
    * DsoRules that are in the store already are left as they are.
    */
  def insertBackfilledDsoRules(transactions: Seq[Transaction], cursor: DsoRulesBackfillCursor)(
      implicit tc: TraceContext
  ): Future[Unit]

  /** Inserts DsoRules backfilled from peers, and persists `cursor` in the same transaction,
    * so that backfilling never skips a page. DsoRules that are in the store already are left as they are.
    */
  def insertPeerDsoRules(rows: Seq[HistoricalDsoRules], cursor: DsoRulesBackfillCursor)(implicit
      tc: TraceContext
  ): Future[Unit]

  def isBackfillingComplete()(implicit tc: TraceContext): Future[Boolean]

  def markBackfillingComplete()(implicit tc: TraceContext): Future[Unit]
}
