// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.store.votesbackfilling

import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.logging.{NamedLoggerFactory, NamedLogging}
import com.digitalasset.canton.topology.PartyId
import com.digitalasset.canton.tracing.TraceContext
import org.lfdecentralizedtrust.splice.environment.ledger.api.TransactionTreeUpdate
import org.lfdecentralizedtrust.splice.scan.store.backfilling.FoundingSvHistory
import org.lfdecentralizedtrust.splice.scan.store.backfilling.FoundingSvHistory.{
  FromGenesis,
  HistoryStart,
  NotFromGenesis,
}
import org.lfdecentralizedtrust.splice.scan.store.db.DbVotesStore
import org.lfdecentralizedtrust.splice.scan.store.db.DbVotesStore.PeerVoteResult
import org.lfdecentralizedtrust.splice.store.{PageLimit, UpdateHistory}

import scala.concurrent.{ExecutionContext, Future}

/** Where [[VotesStoreBackfilling]] reads the vote results from on a Scan that has them itself:
  * the update history of this Scan, if it starts with the transaction that founded the network.
  */
trait LocalVotesSource {
  import LocalVotesSource.*

  def historyStart()(implicit tc: TraceContext): Future[HistoryStart]

  /** The vote results in a page of at most `count` updates strictly before `before`, newest first. */
  def votesBefore(start: FromGenesis, before: CantonTimestamp, count: Int)(implicit
      tc: TraceContext
  ): Future[Page]
}

object LocalVotesSource {

  /** @param oldestRecordTime the record time of the oldest update in the page (whether or not it has votes),
    *                         empty if there is no update before the requested record time.
    */
  final case class Page(votes: Seq[PeerVoteResult], oldestRecordTime: Option[CantonTimestamp])
}

class UpdateHistoryVotesSource(
    updateHistory: UpdateHistory,
    dsoParty: PartyId,
    migrationId: Long,
    override protected val loggerFactory: NamedLoggerFactory,
)(implicit ec: ExecutionContext)
    extends LocalVotesSource
    with NamedLogging {
  import LocalVotesSource.*

  override def historyStart()(implicit tc: TraceContext): Future[HistoryStart] =
    FoundingSvHistory.historyStart(updateHistory, dsoParty).map {
      // votesBefore reads backwards from the store to the founding transaction within the current migration id,
      // so it cannot reach a founding transaction in an older one
      case start: FromGenesis if start.migrationId != migrationId => NotFromGenesis
      case start => start
    }

  override def votesBefore(start: FromGenesis, before: CantonTimestamp, count: Int)(implicit
      tc: TraceContext
  ): Future[Page] =
    updateHistory
      .getUpdatesBefore(
        migrationId,
        start.synchronizerId,
        beforeRecordTime = before,
        atOrAfterRecordTime = Some(start.foundingRecordTime),
        PageLimit.tryCreate(count),
      )
      .map { updates =>
        Page(
          votes = updates.flatMap(_.update.update match {
            case TransactionTreeUpdate(tx) => DbVotesStore.backfilledVoteResults(tx)
            case _ => Seq.empty
          }),
          oldestRecordTime = updates.map(_.update.update.recordTime).minOption,
        )
      }
}
