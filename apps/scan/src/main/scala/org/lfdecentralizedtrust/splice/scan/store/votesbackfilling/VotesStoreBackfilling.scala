// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.store.votesbackfilling

import com.digitalasset.canton.config.NonNegativeFiniteDuration
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.logging.{NamedLoggerFactory, NamedLogging}
import com.digitalasset.canton.time.Clock
import com.digitalasset.canton.tracing.{Spanning, TraceContext}
import io.opentelemetry.api.trace.Tracer
import org.apache.pekko.NotUsed
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.pattern.after
import org.apache.pekko.stream.scaladsl.{Sink, Source}
import org.lfdecentralizedtrust.splice.{PekkoRetryableService, PekkoRetryingService}
import org.lfdecentralizedtrust.splice.config.AutomationConfig
import org.lfdecentralizedtrust.splice.environment.RetryProvider
import org.lfdecentralizedtrust.splice.scan.store.db.DbVotesStore.{
  UndecodablePeerVoteResult,
  VotesBackfillCursor,
}

import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success}

/** Backfills `votes_store_results` with the vote results from before the first transaction that
  * the votes store ingested (see `DbVotesStore.getFirstIngestedRecordTime`).
  *
  * - A Scan whose txlog is fully backfilled is migrated by the Flyway migration `V084__votes_store_from_txlog.sql`,
  *   which copies the vote results of the txlog and marks backfilling as complete.
  * - The Scan of the founding SV on a new network has no peers to ask, but has all missing vote results in
  *   its own update history, and copies them from there. It only does so if its update history starts with
  *   the founding transaction of the network, at most `maxLocalHistory` before the votes store started
  *   ingesting. The bound keeps the amount of update history to read small: on a long-running network,
  *   reading it all would take very long.
  * - All other Scans read from peer Scans, until the peers say that there is nothing older. They never
  *   read their own update history, whatever is in there: it starts later than the network, or it is
  *   copied from elsewhere and may still have gaps (see [[VotesStoreBackfilling.chooseSource]]).
  *
  * One Pekko stream, walking backwards in time one page at a time; modeled on
  * [[org.lfdecentralizedtrust.splice.scan.store.bulk.backfilling.BulkStorageBackfilling]].
  */
class VotesStoreBackfilling(
    pollingInterval: NonNegativeFiniteDuration,
    pageSize: Int,
    isFoundingSv: Boolean,
    maxLocalHistory: NonNegativeFiniteDuration,
    local: LocalVotesSource,
    peers: PeerVotesSource,
    votesStore: VotesBackfillingStore,
    override val loggerFactory: NamedLoggerFactory,
)(implicit actorSystem: ActorSystem, ec: ExecutionContext)
    extends NamedLogging
    with Spanning
    with PekkoRetryableService[VotesStoreBackfilling.Step] {

  import VotesStoreBackfilling.*

  private[votesbackfilling] def serviceSource()(implicit tc: TraceContext): Source[Step, NotUsed] =
    mksrc().concat(Source.never)

  private[votesbackfilling] def mksrc()(implicit tc: TraceContext): Source[Step, NotUsed] =
    Source.future(votesStore.isBackfillingComplete()).flatMapConcat { complete =>
      if (complete) {
        logger.info("Vote store backfilling is already complete, nothing to do")
        Source.empty
      } else {
        logger.info("Starting vote store backfilling")
        walk[State](NotStarted)(step)
      }
    }

  private def step(state: State)(implicit tc: TraceContext): Future[Emitted[State]] =
    state match {
      case NotStarted => initialize()
      case Backfilling(cursor, FromPeers) => peerStep(cursor)
      case Backfilling(cursor, FromLocalHistory(start)) => localStep(cursor, start)
    }

  /** Resumes from the persisted cursor, or starts at the first transaction the votes store ingested.
    *
    * Backfilling covers everything strictly before that transaction. Record times are only ordered
    * within a synchronizer, so this relies on votes only existing on the main synchronizer: votes
    * are signed by the SVs, which only exist there.
    */
  private def initialize()(implicit tc: TraceContext): Future[Emitted[State]] =
    votesStore.getFirstIngestedRecordTime().flatMap {
      case None =>
        logger.debug(
          "The vote store has not ingested any transaction yet, waiting before starting backfilling"
        )
        waitThen(NotStarted, WaitingForLiveIngestion)
      case Some(firstIngested) =>
        chooseSource(firstIngested).flatMap {
          case None => waitThen(NotStarted, WaitingForUpdateHistory)
          case Some(source) =>
            votesStore.getBackfillingCursor().flatMap {
              case Some(cursor) =>
                logger.info(s"Resuming vote store backfilling from $cursor, $source")
                continueWith(Backfilling(cursor, source), Resumed(cursor))
              case None =>
                val cursor = VotesBackfillCursor(firstIngested, 0)
                logger.info(s"Starting vote store backfilling from $cursor, $source")
                continueWith(Backfilling(cursor, source), Started(cursor))
            }
        }
    }

  /** Where to read the vote results before `firstIngested` from, or `None` if that cannot be decided yet. */
  private def chooseSource(
      firstIngested: CantonTimestamp
  )(implicit tc: TraceContext): Future[Option[BackfillingSource]] =
    local.historyStart().map { start =>
      VotesStoreBackfilling
        .chooseSource(isFoundingSv, start, firstIngested, maxLocalHistory) match {
        case WaitFor(reason) =>
          logger.debug(s"$reason, waiting")
          None
        case Use(source, reason) =>
          logger.info(s"Backfilling the vote store $source: $reason")
          Some(source)
      }
    }

  private def localStep(
      cursor: VotesBackfillCursor,
      start: LocalVotesSource.FromGenesis,
  )(implicit tc: TraceContext): Future[Emitted[State]] = {
    // A cursor that peer backfilling left in the middle of a transaction: read that transaction again,
    // inserting the vote results that are there already does not do anything.
    val before =
      if (cursor.eventNumber > 0) cursor.recordTime.immediateSuccessor else cursor.recordTime
    local
      .votesBefore(start, before, pageSize)
      .transformWith {
        case Success(LocalVotesSource.Page(_, None)) =>
          logger.info(
            "The update history has no updates before the current cursor: the founding transaction is reached, " +
              "vote store backfilling is complete"
          )
          votesStore.markBackfillingComplete().flatMap(_ => lastStep(Completed))
        case Success(LocalVotesSource.Page(votes, Some(oldestRecordTime))) =>
          val newCursor = VotesBackfillCursor(oldestRecordTime, 0)
          votesStore
            .insertPeerVoteResults(votes, newCursor)
            .map { _ =>
              logger.info(
                s"Backfilled ${votes.size} vote results from the update history, down to $newCursor"
              )
              Emitted(
                LocalPageBackfilled(votes.size, newCursor),
                Some(Backfilling(newCursor, FromLocalHistory(start))),
              )
            }
        case Failure(ex) =>
          retryLater(cursor, FromLocalHistory(start), WaitingForUpdateHistory, ex)
      }
  }

  private def peerStep(
      cursor: VotesBackfillCursor
  )(implicit tc: TraceContext): Future[Emitted[State]] =
    peers
      .votesBefore(cursor, pageSize)
      .transformWith {
        case Success(votes) if votes.isEmpty =>
          logger.info(
            "Peers report no votes before the current cursor: genesis is reached, vote store backfilling is complete"
          )
          votesStore.markBackfillingComplete().flatMap(_ => lastStep(Completed))
        case Success(votes) =>
          val newCursor = votes
            .minByOption(row => (row.recordTime, row.eventNumber))
            .map(row => VotesBackfillCursor(row.recordTime, row.eventNumber))
            .getOrElse(cursor)
          votesStore
            .insertPeerVoteResults(votes, newCursor)
            .map { _ =>
              logger.info(
                s"Backfilled ${votes.size} vote results from peers, down to $newCursor"
              )
              Emitted(
                PeerPageBackfilled(votes.size, newCursor),
                Some(Backfilling(newCursor, FromPeers)),
              )
            }
        case Failure(ex) =>
          retryLater(cursor, FromPeers, WaitingForPeers(cursor), ex)
      }

  private def retryLater(
      cursor: VotesBackfillCursor,
      source: BackfillingSource,
      step: Step,
      ex: Throwable,
  )(implicit tc: TraceContext): Future[Emitted[State]] = {
    ex match {
      case _: UndecodablePeerVoteResult =>
        // Every Scan can see and must be able to decode all vote results, so this is never expected.
        // Retrying does not help until this app is upgraded, but neither does giving up.
        logger.warn(
          s"Vote store backfilling is stuck at $cursor, retrying in ${pollingInterval}: ${ex.getMessage}",
          ex,
        )
      case _ =>
        logger.info(
          s"Could not backfill votes $source yet, retrying in ${pollingInterval}: ${ex.getMessage}"
        )
    }
    waitThen(Backfilling(cursor, source), step)
  }

  private def walk[S](initial: S)(stepFrom: S => Future[Emitted[S]]): Source[Step, NotUsed] =
    Source.unfoldAsync[Option[S], Step](Some(initial)) {
      case Some(state) => stepFrom(state).map(emitted => Some((emitted.nextState, emitted.step)))
      case None => Future.successful(None)
    }

  private def continueWith[S](state: S, step: Step): Future[Emitted[S]] =
    Future.successful(Emitted(step, Some(state)))

  private def lastStep[S](step: Step): Future[Emitted[S]] =
    Future.successful(Emitted(step, None))

  private def waitThen[S](state: S, step: Step): Future[Emitted[S]] =
    after(pollingInterval.underlying, actorSystem.scheduler)(continueWith(state, step))

  override def asPekkoRetryingService(
      automationConfig: AutomationConfig,
      backoffClock: Clock,
      retryProvider: RetryProvider,
  )(implicit tracer: Tracer): PekkoRetryingService[Step] =
    withNewTrace(description) { implicit traceContext => _ =>
      new PekkoRetryingService(
        serviceSource(),
        Sink.ignore,
        automationConfig,
        backoffClock,
        description,
        retryProvider,
        loggerFactory,
      )
    }
}

object VotesStoreBackfilling {
  val description = "VotesStoreBackfilling"

  private[votesbackfilling] sealed trait BackfillingSource extends Product with Serializable
  private[votesbackfilling] case object FromPeers extends BackfillingSource {
    override def toString: String = "from peers"
  }
  private[votesbackfilling] final case class FromLocalHistory(start: LocalVotesSource.FromGenesis)
      extends BackfillingSource {
    override def toString: String = "from the update history"
  }

  private[votesbackfilling] sealed trait SourceChoice extends Product with Serializable
  private[votesbackfilling] final case class WaitFor(reason: String) extends SourceChoice
  private[votesbackfilling] final case class Use(source: BackfillingSource, reason: String)
      extends SourceChoice

  /** Chooses where to read the vote results before `firstIngested` from.
    *
    * The update history of this Scan is only used on the founding SV: its Scan ingests from the founding
    * transaction on, and never copies update history from elsewhere, so an update history that starts with
    * the founding transaction has every update between that and `firstIngested`.
    * The update history of any other Scan may start with the founding transaction as well, but be
    * incomplete after it, e.g., while it is being loaded from bulk storage.
    *
    * Even on the founding SV, the update history is not used if
    * - it does not start with the founding transaction in the current migration id (see
    *   [[LocalVotesSource.NotFromGenesis]]), e.g., after a hard synchronizer migration, or once it is pruned, or
    * - the founding transaction is more than `maxLocalHistory` before `firstIngested`.
    *
    * @param isFoundingSv whether this is the Scan of the SV that founded the network
    * @param localHistoryStart where the update history of this Scan starts
    */
  private[votesbackfilling] def chooseSource(
      isFoundingSv: Boolean,
      localHistoryStart: LocalVotesSource.HistoryStart,
      firstIngested: CantonTimestamp,
      maxLocalHistory: NonNegativeFiniteDuration,
  ): SourceChoice =
    localHistoryStart match {
      case _ if !isFoundingSv =>
        Use(FromPeers, "this is not the Scan of the founding SV")
      case LocalVotesSource.NotIngested =>
        WaitFor("The update history has not ingested anything yet")
      case LocalVotesSource.NotFromGenesis =>
        Use(
          FromPeers,
          "the update history does not start with the founding transaction in the current migration id",
        )
      case start: LocalVotesSource.FromGenesis =>
        val localHistory =
          java.time.Duration.between(start.foundingRecordTime.toInstant, firstIngested.toInstant)
        if (localHistory.compareTo(maxLocalHistory.asJava) > 0)
          Use(
            FromPeers,
            s"the update history starts with the founding transaction at ${start.foundingRecordTime}, " +
              s"but that is more than $maxLocalHistory before the vote store started ingesting at $firstIngested, " +
              "which is too much update history to read",
          )
        else if (start.ingestedUpTo.exists(_ >= firstIngested))
          Use(
            FromLocalHistory(start),
            s"the update history starts with the founding transaction at ${start.foundingRecordTime}",
          )
        else
          WaitFor(
            s"The update history has not ingested up to $firstIngested yet (${start.ingestedUpTo})"
          )
    }

  private sealed trait State extends Product with Serializable
  private case object NotStarted extends State
  private final case class Backfilling(cursor: VotesBackfillCursor, source: BackfillingSource)
      extends State

  private final case class Emitted[+S](step: Step, nextState: Option[S])

  sealed trait Step extends Product with Serializable
  case object WaitingForLiveIngestion extends Step
  case object WaitingForUpdateHistory extends Step
  final case class Started(cursor: VotesBackfillCursor) extends Step
  final case class Resumed(cursor: VotesBackfillCursor) extends Step
  final case class PeerPageBackfilled(count: Int, cursor: VotesBackfillCursor) extends Step
  final case class LocalPageBackfilled(count: Int, cursor: VotesBackfillCursor) extends Step
  final case class WaitingForPeers(cursor: VotesBackfillCursor) extends Step
  case object Completed extends Step
}
