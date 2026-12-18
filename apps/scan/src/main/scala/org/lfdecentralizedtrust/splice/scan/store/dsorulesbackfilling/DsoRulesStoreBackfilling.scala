// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.scan.store.dsorulesbackfilling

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
import org.lfdecentralizedtrust.splice.scan.store.backfilling.FoundingSvHistory
import org.lfdecentralizedtrust.splice.scan.store.backfilling.FoundingSvHistory.{
  BackfillingSource,
  FromLocalHistory,
  FromPeers,
  SourceChoice,
  Use,
  WaitFor,
}
import org.lfdecentralizedtrust.splice.scan.store.db.DbDsoRulesStore.DsoRulesBackfillCursor
import org.lfdecentralizedtrust.splice.scan.store.dsorulesbackfilling.LocalDsoRulesSource.{
  Complete,
  CompleteHistory,
  Incomplete,
  LocalHistory,
  Truncated,
}

import scala.concurrent.{ExecutionContext, Future}
import scala.util.{Failure, Success}

/** Backfills `dso_rules_store` with the DsoRules that were created before the first transaction that
  * the DsoRules store ingested (see `DbDsoRulesStore.getFirstIngestedRecordTime`).
  *
  * - A Scan whose update history has all of them copies them from there: it walks backwards in time one window
  *   of the update history at a time, and then reads the DsoRules that were created by import updates, one per
  *   hard synchronizer migration. They are inserted like the ingestion does it, so that the stored JSON is the same.
  * - All other Scans read from peer Scans, one page at a time, until the peers say that there is nothing older.
  *
  * The txlog has no DsoRules, so on a network that existed before this store, the DsoRules created before it are
  * only in the update history. A Scan whose update history has been backfilled completely, and still starts with
  * the founding transaction, therefore reads them from there, however far back that goes. Only the updates that
  * create a DsoRules are read, which keeps this affordable for a one-time backfilling.
  *
  * The source is chosen by [[DsoRulesStoreBackfilling.chooseSource]]. One Pekko stream, modeled on
  * [[org.lfdecentralizedtrust.splice.scan.store.votesbackfilling.VotesStoreBackfilling]].
  */
class DsoRulesStoreBackfilling(
    pollingInterval: NonNegativeFiniteDuration,
    pageSize: Int,
    isFoundingSv: Boolean,
    maxLocalHistory: NonNegativeFiniteDuration,
    local: LocalDsoRulesSource,
    peers: PeerDsoRulesSource,
    dsoRulesStore: DsoRulesBackfillingStore,
    override val loggerFactory: NamedLoggerFactory,
)(implicit actorSystem: ActorSystem, ec: ExecutionContext)
    extends NamedLogging
    with Spanning
    with PekkoRetryableService[DsoRulesStoreBackfilling.Step] {

  import DsoRulesStoreBackfilling.*

  private[dsorulesbackfilling] def serviceSource()(implicit
      tc: TraceContext
  ): Source[Step, NotUsed] =
    mksrc().concat(Source.never)

  private[dsorulesbackfilling] def mksrc()(implicit tc: TraceContext): Source[Step, NotUsed] =
    Source
      .future(dsoRulesStore.initialized.flatMap(_ => dsoRulesStore.isBackfillingComplete()))
      .flatMapConcat { complete =>
        if (complete) {
          logger.info("DsoRules store backfilling is already complete, nothing to do")
          Source.empty
        } else {
          logger.info("Starting DsoRules store backfilling")
          walk[State](NotStarted)(step)
        }
      }

  private def step(state: State)(implicit tc: TraceContext): Future[Emitted[State]] =
    state match {
      case NotStarted => initialize()
      case Backfilling(cursor, FromPeers) => peerStep(cursor)
      case Backfilling(cursor, FromLocalHistory(history)) =>
        if (cursor.recordTime <= history.firstRecordTime) importStep(history)
        else localStep(cursor, history)
    }

  /** Resumes from the persisted cursor, or starts at the first transaction the DsoRules store ingested.
    *
    * Backfilling covers everything strictly before that transaction.
    */
  private def initialize()(implicit tc: TraceContext): Future[Emitted[State]] =
    dsoRulesStore.getFirstIngestedRecordTime().flatMap {
      case None =>
        logger.debug(
          "The DsoRules store has not ingested any transaction yet, waiting before starting backfilling"
        )
        waitThen(NotStarted, WaitingForLiveIngestion)
      case Some(firstIngested) =>
        chooseSource(firstIngested).flatMap {
          case None => waitThen(NotStarted, WaitingForUpdateHistory)
          case Some(source) =>
            dsoRulesStore.getBackfillingCursor().flatMap {
              case Some(cursor) =>
                logger.info(s"Resuming DsoRules store backfilling from $cursor, $source")
                continueWith(Backfilling(cursor, source), Resumed(cursor))
              case None =>
                val cursor = DsoRulesBackfillCursor(firstIngested, 0, "")
                logger.info(s"Starting DsoRules store backfilling from $cursor, $source")
                continueWith(Backfilling(cursor, source), Started(cursor))
            }
        }
    }

  /** Where to read the DsoRules before `firstIngested` from, or `None` if that cannot be decided yet. */
  private def chooseSource(
      firstIngested: CantonTimestamp
  )(implicit tc: TraceContext): Future[Option[DsoRulesSource]] =
    local.history().map {
      case None =>
        logger.debug("The update history is not ready yet, waiting")
        None
      case Some(history) =>
        DsoRulesStoreBackfilling
          .chooseSource(isFoundingSv, history, firstIngested, maxLocalHistory) match {
          case WaitFor(reason) =>
            logger.debug(s"$reason, waiting")
            None
          case Use(source, reason) =>
            logger.info(s"Backfilling the DsoRules store $source: $reason")
            Some(source)
        }
    }

  private def localStep(
      cursor: DsoRulesBackfillCursor,
      history: CompleteHistory,
  )(implicit tc: TraceContext): Future[Emitted[State]] = {
    // A cursor that peer backfilling left in the middle of a record time: read that record time again,
    // inserting the DsoRules that are there already does not do anything.
    val before =
      if (cursor.eventNumber > 0 || cursor.contractId.nonEmpty) cursor.recordTime.immediateSuccessor
      else cursor.recordTime
    local
      .transactionsBefore(history, before, pageSize)
      .flatMap { page =>
        // Everything in the window starting here is in the store once the page is inserted. DsoRules
        // that were created in the same update as the first one in the window are in the page.
        val newCursor = DsoRulesBackfillCursor(page.coveredDownTo, 0, "")
        dsoRulesStore.insertBackfilledDsoRules(page.transactions, newCursor).map { _ =>
          logger.info(
            s"Backfilled the DsoRules of ${page.transactions.size} updates from the update history, down to $newCursor"
          )
          Emitted(
            LocalPageBackfilled(page.transactions.size, newCursor),
            Some(Backfilling(newCursor, FromLocalHistory(history))),
          )
        }
      }
      .transformWith {
        case Success(emitted) => Future.successful(emitted)
        case Failure(ex) => retryLater(FromLocalHistory(history), WaitingForUpdateHistory, ex)
      }
  }

  /** The last step: the DsoRules that were created by import updates, which have the record time
    * `CantonTimestamp.MinValue` and are not between the others. They are few: one for each hard
    * synchronizer migration.
    */
  private def importStep(
      history: CompleteHistory
  )(implicit tc: TraceContext): Future[Emitted[State]] =
    local
      .importTransactions()
      .flatMap { transactions =>
        val cursor = DsoRulesBackfillCursor(CantonTimestamp.MinValue, 0, "")
        dsoRulesStore.insertBackfilledDsoRules(transactions, cursor).flatMap { _ =>
          logger.info(
            s"Backfilled the DsoRules of ${transactions.size} import updates from the update history, " +
              "DsoRules store backfilling is complete"
          )
          dsoRulesStore.markBackfillingComplete().flatMap(_ => lastStep(Completed))
        }
      }
      .transformWith {
        case Success(emitted) => Future.successful(emitted)
        case Failure(ex) => retryLater(FromLocalHistory(history), WaitingForUpdateHistory, ex)
      }

  private def peerStep(
      cursor: DsoRulesBackfillCursor
  )(implicit tc: TraceContext): Future[Emitted[State]] =
    peers
      .dsoRulesBefore(cursor, pageSize)
      .flatMap { rows =>
        rows.minByOption(row => (row.recordTime, row.eventNumber, row.contractId)) match {
          case None =>
            logger.info(
              "Peers report no DsoRules before the current cursor: genesis is reached, " +
                "DsoRules store backfilling is complete"
            )
            dsoRulesStore.markBackfillingComplete().flatMap(_ => lastStep(Completed))
          case Some(oldest) =>
            val newCursor =
              DsoRulesBackfillCursor(oldest.recordTime, oldest.eventNumber, oldest.contractId)
            dsoRulesStore.insertPeerDsoRules(rows, newCursor).map { _ =>
              logger.info(s"Backfilled ${rows.size} DsoRules from peers, down to $newCursor")
              Emitted(
                PeerPageBackfilled(rows.size, newCursor),
                Some(Backfilling(newCursor, FromPeers)),
              )
            }
        }
      }
      .transformWith {
        case Success(emitted) => Future.successful(emitted)
        case Failure(ex) => retryLater(FromPeers, WaitingForPeers(cursor), ex)
      }

  /** Starts over from the persisted cursor, which was not updated by the failed step. */
  private def retryLater(source: DsoRulesSource, step: Step, ex: Throwable)(implicit
      tc: TraceContext
  ): Future[Emitted[State]] = {
    logger.info(
      s"Could not backfill the DsoRules store $source yet, retrying in $pollingInterval: ${ex.getMessage}",
      ex,
    )
    waitThen(NotStarted, step)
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

object DsoRulesStoreBackfilling {
  val description = "DsoRulesStoreBackfilling"

  private type DsoRulesSource = BackfillingSource[CompleteHistory]

  /** Chooses where to read the DsoRules before `firstIngested` from: the update history of this Scan if
    * it has every update since the start of the network, i.e., if
    * - the backfilling of the update history from peers completed, and the update history still starts with
    *   the founding transaction, i.e., it was not pruned since (see [[LocalDsoRulesSource.Truncated]]), or
    * - this is the Scan of the founding SV, and its update history starts with the founding transaction,
    *   see [[FoundingSvHistory.choose]].
    * Otherwise, e.g., while the update history is backfilled, or if it is loaded from bulk storage, the
    * peer Scans.
    */
  private[dsorulesbackfilling] def chooseSource(
      isFoundingSv: Boolean,
      history: LocalHistory,
      firstIngested: CantonTimestamp,
      maxLocalHistory: NonNegativeFiniteDuration,
  ): SourceChoice[CompleteHistory] =
    history match {
      case Complete(complete, ingestedUpTo) =>
        if (ingestedUpTo.exists(_ >= firstIngested))
          Use(FromLocalHistory(complete), "the backfilling of the update history is complete")
        else
          WaitFor(s"The update history has not ingested up to $firstIngested yet ($ingestedUpTo)")
      case Truncated =>
        Use(
          FromPeers,
          "the backfilling of the update history is complete, but it does not start with the founding " +
            "transaction of the network anymore, e.g., because it was pruned",
        )
      case Incomplete(start) =>
        FoundingSvHistory.choose(
          isFoundingSv,
          start,
          firstIngested,
          maxLocalHistory,
          store = "the DsoRules store",
        ) match {
          case waitFor: WaitFor => waitFor
          case Use(FromPeers, reason) => Use(FromPeers, reason)
          case Use(FromLocalHistory(genesis), reason) =>
            Use(FromLocalHistory(CompleteHistory(genesis.foundingRecordTime)), reason)
        }
    }

  private sealed trait State extends Product with Serializable
  private case object NotStarted extends State
  private final case class Backfilling(cursor: DsoRulesBackfillCursor, source: DsoRulesSource)
      extends State

  private final case class Emitted[+S](step: Step, nextState: Option[S])

  sealed trait Step extends Product with Serializable
  case object WaitingForLiveIngestion extends Step
  case object WaitingForUpdateHistory extends Step
  final case class Started(cursor: DsoRulesBackfillCursor) extends Step
  final case class Resumed(cursor: DsoRulesBackfillCursor) extends Step
  final case class LocalPageBackfilled(count: Int, cursor: DsoRulesBackfillCursor) extends Step
  final case class PeerPageBackfilled(count: Int, cursor: DsoRulesBackfillCursor) extends Step
  final case class WaitingForPeers(cursor: DsoRulesBackfillCursor) extends Step
  case object Completed extends Step
}
