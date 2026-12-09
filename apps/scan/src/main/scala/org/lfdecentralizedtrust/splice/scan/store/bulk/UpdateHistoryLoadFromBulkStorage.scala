// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.store
package bulk

import com.daml.metrics.api.MetricHandle.{Counter, Gauge}
import com.daml.metrics.api.MetricsContext
import com.digitalasset.nonempty.NonEmpty
import com.digitalasset.nonempty.NonEmptyReturningOps.*
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.logging.{NamedLoggerFactory, NamedLogging}
import com.digitalasset.canton.time.Clock
import com.digitalasset.canton.topology.SynchronizerId
import com.digitalasset.canton.tracing.{Spanning, TraceContext}
import com.digitalasset.canton.util.NoCopy
import io.circe.Codec
import io.circe.generic.semiauto.deriveCodec
import io.opentelemetry.api.trace.Tracer
import org.apache.pekko.NotUsed
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.pattern.after
import org.apache.pekko.stream.scaladsl.{Flow, Sink, Source}
import org.lfdecentralizedtrust.splice.{PekkoRetryableService, PekkoRetryingService}
import org.lfdecentralizedtrust.splice.config.AutomationConfig
import org.lfdecentralizedtrust.splice.environment.RetryProvider
import org.lfdecentralizedtrust.splice.scan.config.{
  BulkStorageConfig,
  ScanStorageConfig,
  UpdateHistoryLoadConfig,
}
import org.lfdecentralizedtrust.splice.store.{
  S3BucketConnection,
  TimestampWithMigrationId,
  TreeUpdateWithMigrationId,
  UpdateHistory,
}
import historystart.{HistoryReadiness, HistoryStart}

import scala.concurrent.{ExecutionContext, Future}
import scala.concurrent.duration.*

/** Loads update history from this Scan's own bulk storage into the database,
  * for the record times before the updates it ingested itself.
  *
  * A Scan whose history starts after genesis, at `t`, ingests updates from
  * about `t` on. The update segments before its first own segment are copied
  * from its peers and committed to its bucket by bulk storage backfilling.
  * This loads the updates of those segments that are older than the
  * earliest update stored after `t`, segment by segment, starting from the
  * segment that contains the start of the analyzable time window (genesis when
  * the window is unlimited). Before loading the first segment, it deletes the
  * updates this Scan stored itself before then. Updates that are already
  * stored are skipped, so a segment can be loaded again after a restart.
  *
  * A segment is loaded once the committed segment progress covers it. After
  * each loaded segment, the last loaded segment is recorded, so a restart
  * continues with the segment after it. The time up to which it loads is
  * recorded before loading anything, because the loaded updates after `t`
  * would make a restart compute an earlier one. Once everything is loaded,
  * or there is nothing to load, the load is recorded as complete, and
  * [[HistoryReadiness.isUpdateHistoryLoaded]] tells the Scan
  * components that wait for it. A restart then does nothing, unless the
  * analyzable time window was widened to start before the time from which
  * the update history is loaded: then it loads the segments before that time
  * too.
  */
final class UpdateHistoryLoadFromBulkStorage(
    config: UpdateHistoryLoadConfig,
    storageConfig: ScanStorageConfig,
    updateHistory: UpdateHistory,
    segments: UpdateHistoryLoadFromBulkStorage.CommittedSegments,
    historyReadiness: HistoryReadiness,
    progress: UpdateHistoryLoadFromBulkStorage.Progress,
    loadedUpdates: Counter,
    override val loggerFactory: NamedLoggerFactory,
)(implicit actorSystem: ActorSystem, ec: ExecutionContext)
    extends NamedLogging
    with Spanning
    with PekkoRetryableService[UpdateHistoryLoadFromBulkStorage.Step] {

  import UpdateHistoryLoadFromBulkStorage.*

  /** The steps of the load; completes when everything up to the history start
    * is loaded, or nothing is to be loaded. Progress is read again each time
    * the source is materialized, i.e. on each restart.
    */
  private[bulk] def mksrc()(implicit tc: TraceContext): Source[Step, NotUsed] =
    Source.unfoldAsync[State, Step](State.Starting) {
      case State.Starting => start()
      case State.Loading(loadBefore, next) => continueWith(loadBefore, next)
      case State.Finished => Future.successful(None)
    }

  private def start()(implicit tc: TraceContext): Future[Option[(State, Step)]] =
    progress.isLoadComplete().flatMap {
      case false => startLoading()
      case true =>
        progress.readLoadedFrom().flatMap {
          // The history starts at genesis
          case None => alreadyLoaded()
          case Some(loadedFrom) =>
            lowerBound() match {
              case None => waitFor("the start of the analyzable time window to be known")
              // The window holds the updates after its start, and the
              // update history has every update from loadedFrom on.
              case Some(lower) if lower.immediateSuccessor < loadedFrom =>
                reopen(lower, loadedFrom)
              case Some(_) => alreadyLoaded()
            }
        }
    }

  private[this] def alreadyLoaded()(implicit tc: TraceContext): Future[Option[(State, Step)]] = {
    logger.info("Update history is already loaded from bulk storage")
    Future.successful(Some((State.Finished, AlreadyLoaded)))
  }

  /** Loads the segments between the start of the analyzable time window,
    * which was widened, and the time from which the update history is loaded,
    * as a load up to that time. Before that time, only later migrations' ACS
    * import updates, which stay, and segments loaded before a gap are stored,
    * so the deletion before loading deletes only what is loaded again.
    */
  private[this] def reopen(lower: CantonTimestamp, loadedFrom: CantonTimestamp)(implicit
      tc: TraceContext
  ): Future[Option[(State, Step)]] =
    progress.readLoadBefore().flatMap { recorded =>
      logger.info(
        s"The analyzable time window now starts at $lower, before $loadedFrom, from which the update history is loaded from bulk storage: loading the update history before then too"
      )
      val reopened = recorded match {
        case Some(loadBefore) => progress.reopen(loadBefore.copy(timestamp = loadedFrom))
        case None => Future.unit
      }
      reopened.flatMap(_ => startLoading())
    }

  private[this] def startLoading()(implicit tc: TraceContext): Future[Option[(State, Step)]] =
    if (!updateHistory.isReady) waitFor("the update history to be initialized")
    else
      historyReadiness.historyStart().flatMap {
        case None => waitFor("the history start of this Scan to be determined")
        case Some(HistoryStart.Genesis) =>
          logger
            .info("This Scan holds update history from genesis, nothing to load from bulk storage")
          progress.markLoadComplete().map(_ => Some((State.Finished, NothingToLoad)))
        case Some(from @ HistoryStart.From(historyStart)) =>
          progress.readLoadBefore().flatMap {
            case Some(loadBefore) => loadUpTo(loadBefore)
            case None =>
              updateHistory.getEarliestUpdateAfter(historyStart).flatMap {
                case None =>
                  waitFor(
                    s"this Scan to ingest its first update after its history start $historyStart"
                  )
                case Some(earliest) =>
                  // The segments after the first own one's start are this
                  // Scan's own, committed only once its own dump of them
                  // matches its peers'. So they hold no update it lacks:
                  // either it ingested them, or they are never committed. An
                  // update at that start is in the last segment copied from
                  // the peers, which holds the updates up to and including
                  // its end.
                  val loadBefore = earliest.copy(timestamp =
                    earliest.timestamp min from
                      .firstOwnSegmentStart(storageConfig)
                      .immediateSuccessor
                  )
                  // Recorded before anything is loaded: the loaded updates
                  // after the history start would move it back.
                  progress.persistLoadBefore(loadBefore).flatMap(_ => loadUpTo(loadBefore))
              }
          }
      }

  /** @param loadBefore the record time up to which (exclusive) to load, and
    *   the migration of the earliest update stored after the history start
    */
  private def loadUpTo(
      loadBefore: TimestampWithMigrationId
  )(implicit tc: TraceContext): Future[Option[(State, Step)]] =
    progress.readLastLoadedSegment().flatMap {
      case Some(loaded) =>
        logger.info(
          s"Continuing to load update history from bulk storage after $loaded, up to ${loadBefore.timestamp} (exclusive)"
        )
        continueWith(loadBefore.timestamp, Next.After(loaded))
      case None =>
        lowerBound() match {
          case None => waitFor("the start of the analyzable time window to be known")
          case Some(lower) =>
            logger.info(
              s"Replacing the update history before ${loadBefore.timestamp} with the one in bulk storage, " +
                s"loaded from the segment containing $lower"
            )
            // What this Scan stored itself before then is not its share of
            // the history: it ingested it before the DSO party was hosted on
            // its participant, with the visibility of the SV party only, and
            // its ACS import updates. Later migrations' ACS import updates
            // stay. No segment is recorded as loaded yet, so if this is
            // interrupted, it is deleted and loaded again. These are row
            // DELETEs on purpose, not pruning, which drops whole partitions.
            // TODO(#8914): Datastream replicates them, but BigQuery
            // production keeps the deleted rows, and misses the loaded ones,
            // whose record times are behind the hourly append's watermark.
            updateHistory
              .deleteEarlierUpdates(loadBefore)
              .flatMap(_ => continueWith(loadBefore.timestamp, Next.First))
        }
    }

  /** The start of the analyzable time window, or genesis if the window is
    * unlimited: where to start loading, and which segments to skip later on.
    * It moves forward with ingestion.
    */
  private def lowerBound(): Option[CantonTimestamp] =
    // startAnalyzableTimeWindow is also None while nothing was ingested since
    // the start of this Scan, so it alone does not tell an unlimited window.
    updateHistory.startAnalyzableTimeWindow.orElse(
      Option.when(updateHistory.analyzableTimeWindowIsUnlimited)(CantonTimestamp.MinValue)
    )

  /** @param loadBefore the record time up to which (exclusive) to load,
    *   recorded before anything was loaded
    */
  private def continueWith(
      loadBefore: CantonTimestamp,
      next: Next,
  )(implicit tc: TraceContext): Future[Option[(State, Step)]] =
    if (next.loadedUpTo.exists(reaches(_, loadBefore))) finished(loadBefore, noGapsFrom = None)
    else
      lowerBound() match {
        // After a restart, until this Scan ingests its next update; loading
        // on without it would also load the days that pruning dropped.
        case None =>
          logger.debug("Waiting for the start of the analyzable time window to be known")
          waitThen(
            State.Loading(loadBefore, next),
            Waiting("the start of the analyzable time window to be known"),
          )
        // Everything before loadBefore is before the start of the window.
        // The segments not loaded leave a gap before loadBefore.
        case Some(lower) if lower >= loadBefore =>
          finished(loadBefore, noGapsFrom = Some(loadBefore))
        case Some(lower) => loadNextSegment(loadBefore, next, lower)
      }

  /** @param noGapsFrom from when the update history has no gaps, if the
    *   load ends with segments it did not load; None if it loaded every
    *   segment up to loadBefore since the recorded time
    */
  private[this] def finished(loadBefore: CantonTimestamp, noGapsFrom: Option[CantonTimestamp])(
      implicit tc: TraceContext
  ): Future[Option[(State, Step)]] =
    for {
      _ <- noGapsFrom match {
        case Some(from) => progress.persistLoadedFrom(from)
        case None =>
          progress.readLoadedFrom().flatMap {
            case None => progress.persistLoadedFrom(loadBefore)
            case Some(_) => Future.unit
          }
      }
      _ <- progress.markLoadComplete()
    } yield {
      logger.info(s"Update history is loaded from bulk storage up to $loadBefore (exclusive)")
      Some((State.Finished, Loaded(loadBefore)))
    }

  private def loadNextSegment(
      loadBefore: CantonTimestamp,
      next: Next,
      lower: CantonTimestamp,
  )(implicit tc: TraceContext): Future[Option[(State, Step)]] =
    nextSegment(next, lower).flatMap {
      case None =>
        val after = next.loadedUpTo.getOrElse(lower)
        logger.debug(s"No committed update segment after $after yet, waiting")
        waitThen(State.Loading(loadBefore, next), WaitingForSegment(after))
      // A segment found after skipping segments without objects can start
      // at or after loadBefore; it holds nothing to load. Skipped segments
      // before the lower bound leave a gap before it.
      case Some(segment) if reaches(segment.fromTimestamp, loadBefore) =>
        finished(loadBefore, noGapsFrom = Some(lower))
      case Some(segment) =>
        for {
          inserted <- loadSegment(segment, loadBefore)
          // The update history has no gaps after the start of the first
          // segment, up to loadBefore once all is loaded. Skipped segments
          // leave a gap before the segment after them. A segment holds the
          // updates after its start.
          _ <-
            if (next.loadedUpTo.forall(_ < segment.fromTimestamp))
              progress.persistLoadedFrom(segment.fromTimestamp.immediateSuccessor)
            else Future.unit
          _ <- progress.persistLastLoadedSegment(segment)
          _ = logger.info(s"Loaded $inserted updates of the segment $segment from bulk storage")
        } yield Some(
          (State.Loading(loadBefore, Next.After(segment)), SegmentLoaded(segment, inserted))
        )
    }

  /** The segment to load next, once it is committed. The first one is found in
    * the bucket: the earliest committed segment ending after the lower bound,
    * which is the genesis segment on a new network. Each following one ends at
    * the next bulk snapshot time after the previous one's end
    * (`computeBulkSnapshotTimeAfter`); those without updates have no objects.
    * When the lower bound has moved past that end, the next one is found in
    * the bucket again: update history pruning drops the days before the start
    * of the analyzable time window, so loading them would be undone, and would
    * fail if pruning drops a day while it is loaded.
    */
  private def nextSegment(next: Next, lower: CantonTimestamp)(implicit
      tc: TraceContext
  ): Future[Option[UpdatesSegment]] =
    next match {
      case Next.First => segments.firstSegmentAfter(lower)
      case Next.After(loaded) =>
        val segment = UpdatesSegment(
          loaded.toTimestamp,
          storageConfig.computeBulkSnapshotTimeAfter(loaded.toTimestamp),
        )
        if (lower >= segment.toTimestamp)
          segments.firstSegmentAfter(lower).map { found =>
            found.foreach(next =>
              logger.info(
                s"Skipping from $loaded to $next: the segments in between end before the start of the analyzable time window $lower"
              )
            )
            found
          }
        else
          segments
            .committedUpTo()
            .map(committed => Option.when(committed.exists(_ >= segment.toTimestamp))(segment))
    }

  /** Inserts the updates of a segment that are older than `loadBefore` and not
    * stored yet, returning how many.
    */
  private def loadSegment(segment: UpdatesSegment, loadBefore: CantonTimestamp)(implicit
      tc: TraceContext
  ): Future[Int] =
    segments
      .updates(segment)
      .filter(_.update.update.recordTime < loadBefore)
      .grouped(config.batchSize)
      .mapConcat(InsertBatch.batchesFromUpdates)
      // The updates of a segment are in record time order, so the partitions
      // from the first one to the end of the segment cover all of them.
      .forFirstElement(first =>
        updateHistory.ensurePartitionsFor(
          first.recordTimeRange._1,
          segment.toTimestamp min loadBefore,
        )
      )
      .mapAsync(1)(insertNotStored)
      .runWith(Sink.fold(0)(_ + _))

  private def insertNotStored(batch: InsertBatch)(implicit
      tc: TraceContext
  ): Future[Int] = {
    val (from, to) = batch.recordTimeRange
    for {
      stored <- updateHistory.getStoredUpdateIds(batch.migrationId, from, to, batch.updateIds)
      notStored = batch.updates.filterNot(u => stored.contains(u.update.update.updateId))
      _ <-
        if (notStored.isEmpty) Future.unit
        else
          updateHistory.destinationHistory
            .insert(batch.migrationId, batch.synchronizerId, notStored.map(_.update))
            .map(_ => loadedUpdates.inc(notStored.size.toLong)(MetricsContext.Empty))
    } yield notStored.size
  }

  private def waitFor(what: String)(implicit tc: TraceContext): Future[Option[(State, Step)]] = {
    logger.debug(s"Waiting for $what before loading update history from bulk storage")
    waitThen(State.Starting, Waiting(what))
  }

  private def waitThen(state: State, step: Step): Future[Option[(State, Step)]] =
    after(config.pollingInterval.underlying, actorSystem.scheduler)(
      Future.successful(Some((state, step)))
    )

  override def asPekkoRetryingService(
      automationConfig: AutomationConfig,
      backoffClock: Clock,
      retryProvider: RetryProvider,
  )(implicit tracer: Tracer): PekkoRetryingService[Step] =
    withNewTrace(description) { implicit traceContext => _ =>
      new PekkoRetryingService(
        // RetryingService takes a source that completes for a failure: it
        // restarts it and reports the service as unhealthy meanwhile. So
        // once the load is done, wait instead of completing.
        mksrc().concat(Source.never),
        Sink.ignore,
        automationConfig,
        backoffClock,
        description,
        retryProvider,
        loggerFactory,
      )
    }
}

object UpdateHistoryLoadFromBulkStorage {
  import org.lfdecentralizedtrust.splice.store.KeyValueStore.timestampCodec

  val description = "UpdateHistoryLoadFromBulkStorage"

  private[this] val lastLoadedSegmentKvStoreKey = "update_history_from_bulk_storage_cursor"

  private[this] val loadBeforeKvStoreKey = "update_history_from_bulk_storage_load_before"

  private[this] val loadCompleteKvStoreKey = "update_history_from_bulk_storage_complete"

  private[this] val loadedFromKvStoreKey = "update_history_from_bulk_storage_loaded_from"

  /** Reads the progress of the load for the Scan components that wait for
    * it. Made only by [[resetProgressIfAsked]] outside this package, after
    * the debug flags reset the progress, so nothing reads it before.
    *
    * @param loadRuns whether the load runs on this Scan ([[runs]])
    */
  private[scan] final class ProgressReader private[bulk] (
      private[bulk] val kvProvider: ScanKeyValueProvider,
      private[bulk] val loadRuns: Boolean,
  ) {

    /** Whether the load is recorded as complete, or does not run and never
      * started. A load turned off before it completed counts as incomplete,
      * because it can leave a gap, until it is turned on again or the debug
      * flags reset its progress.
      */
    private[scan] def isLoadComplete()(implicit
        tc: TraceContext,
        ec: ExecutionContext,
    ): Future[Boolean] =
      readLoadComplete(kvProvider).flatMap {
        case true => Future.successful(true)
        case false if loadRuns => Future.successful(false)
        case false => readLoadBeforeKv(kvProvider).map(_.isEmpty)
      }

    /** Whether the load runs on this Scan and is not recorded as complete, so
      * it may still insert updates into the partitions of the days it loads.
      * A load turned off before it completed inserts nothing.
      */
    private[scan] def isLoading()(implicit
        tc: TraceContext,
        ec: ExecutionContext,
    ): Future[Boolean] =
      if (loadRuns) readLoadComplete(kvProvider).map(!_)
      else Future.successful(false)

    /** From when the loaded update history has no gaps, if the load loaded
      * anything ([[Progress.readLoadedFrom]]).
      */
    private[scan] def readLoadedFrom()(implicit
        tc: TraceContext,
        ec: ExecutionContext,
    ): Future[Option[CantonTimestamp]] =
      readLoadedFromKv(kvProvider)
  }

  /** Forgets all progress of the load when `debugReresolveHistoryStart` or
    * `debugForceStartFromGenesis` is set, so that it starts again: the load
    * depends on the history start of this Scan.
    */
  private[scan] def resetProgressIfAsked(
      config: BulkStorageConfig,
      hasLegacyUpdateHistory: Boolean,
      kvProvider: ScanKeyValueProvider,
  )(implicit tc: TraceContext, ec: ExecutionContext): Future[ProgressReader] = {
    val reset =
      if (config.debugReresolveHistoryStart || config.debugForceStartFromGenesis)
        resetProgress(kvProvider)
      else Future.unit
    reset.map(_ => new ProgressReader(kvProvider, runs(config, hasLegacyUpdateHistory)))
  }

  private[this] def resetProgress(kvProvider: ScanKeyValueProvider)(implicit
      tc: TraceContext,
      ec: ExecutionContext,
  ): Future[Unit] =
    for {
      _ <- kvProvider.store.deleteKey(loadCompleteKvStoreKey)
      _ <- kvProvider.store.deleteKey(loadedFromKvStoreKey)
      _ <- kvProvider.store.deleteKey(lastLoadedSegmentKvStoreKey)
      _ <- kvProvider.store.deleteKey(loadBeforeKvStoreKey)
    } yield ()

  /** Whether the load is recorded as complete: everything before the earliest
    * update stored after the history start is loaded, or there was nothing to
    * load (history from genesis, or the analyzable time window starting
    * after that update).
    */
  private[this] def readLoadComplete(kvProvider: ScanKeyValueProvider)(implicit
      tc: TraceContext,
      ec: ExecutionContext,
  ): Future[Boolean] =
    kvProvider.store
      .readValueAndLogOnDecodingFailure[Boolean](loadCompleteKvStoreKey)
      .value
      .map(_.getOrElse(false))

  private[this] def readLoadBeforeKv(kvProvider: ScanKeyValueProvider)(implicit
      tc: TraceContext,
      ec: ExecutionContext,
  ): Future[Option[TimestampWithMigrationId]] = {
    import Progress.loadBeforeCodec
    kvProvider.store
      .readValueAndLogOnDecodingFailure[TimestampWithMigrationId](loadBeforeKvStoreKey)
      .value
  }

  private[this] def readLoadedFromKv(kvProvider: ScanKeyValueProvider)(implicit
      tc: TraceContext,
      ec: ExecutionContext,
  ): Future[Option[CantonTimestamp]] =
    kvProvider.store
      .readValueAndLogOnDecodingFailure[CantonTimestamp](loadedFromKvStoreKey)
      .value

  /** Why the load does not run even when it is enabled, None if it runs.
    *
    * Update history from before the cutover to partitioned tables stays in
    * the legacy tables, and reads look up rows up to the cutover there only;
    * loaded rows would land in the partitioned tables instead.
    */
  def offBecause(hasLegacyUpdateHistory: Boolean): Option[String] =
    Option.when(hasLegacyUpdateHistory)(
      "this SV has update history from before the cutover to partitioned tables"
    )

  /** Whether the load runs on this Scan: it is enabled, the Scan has bulk
    * storage, and it is not off for another reason.
    */
  private[this] def runs(config: BulkStorageConfig, hasLegacyUpdateHistory: Boolean): Boolean =
    config.loadsUpdateHistory && offBecause(hasLegacyUpdateHistory).isEmpty

  /** Updates inserted together. One insert is for one migration id and
    * synchronizer, so all updates have the same ones.
    */
  private[bulk] final case class InsertBatch private (
      updates: NonEmpty[Vector[TreeUpdateWithMigrationId]]
  ) extends NoCopy {
    def migrationId: Long = updates.head1.migrationId

    def synchronizerId: SynchronizerId = updates.head1.update.synchronizerId

    /** The earliest and the latest record time. */
    val recordTimeRange: (CantonTimestamp, CantonTimestamp) = {
      val recordTimes = updates.map(_.update.update.recordTime)
      (recordTimes.min1, recordTimes.max1)
    }

    def updateIds: NonEmpty[Vector[String]] = updates.map(_.update.update.updateId)
  }

  private[bulk] object InsertBatch {

    /** Splits updates into runs with the same migration id and synchronizer,
      * keeping their order.
      */
    def batchesFromUpdates(updates: Seq[TreeUpdateWithMigrationId]): Seq[InsertBatch] =
      Seq.unfold(updates.toVector) {
        case first +: rest =>
          val (run, others) = rest.span(key(_) == key(first))
          Some((InsertBatch(first +-: run), others))
        case _ => None
      }

    private def key(update: TreeUpdateWithMigrationId): (Long, SynchronizerId) =
      (update.migrationId, update.update.synchronizerId)
  }

  private implicit final class ForFirstElement[T, M](val self: Source[T, M]) {

    /** Runs `f` on the first element before passing it and the others on. */
    def forFirstElement(f: T => Future[Unit])(implicit ec: ExecutionContext): Source[T, M] =
      self.flatMapPrefix(1) {
        case Seq(first) =>
          Flow
            .futureFlow(f(first).map(_ => Flow[T].prepend(Source.single(first))))
            .mapMaterializedValue(_ => NotUsed)
        // Only reached when the upstream completes without any element
        case _ => Flow[T]
      }
  }

  /** The update segments in this Scan's committed bucket. */
  trait CommittedSegments {

    /** The earliest committed segment that ends after `after`, None while there
      * is none.
      */
    def firstSegmentAfter(after: CantonTimestamp)(implicit
        tc: TraceContext
    ): Future[Option[UpdatesSegment]]

    /** The end of the latest committed segment. */
    def committedUpTo()(implicit tc: TraceContext): Future[Option[CantonTimestamp]]

    /** The updates of a committed segment, in the order they were written. */
    def updates(segment: UpdatesSegment)(implicit
        tc: TraceContext
    ): Source[TreeUpdateWithMigrationId, NotUsed]
  }

  final class BucketCommittedSegments(
      reader: BulkStorageReader,
      committedConnection: S3BucketConnection,
      config: UpdateHistoryLoadConfig,
  )(implicit actorSystem: ActorSystem, ec: ExecutionContext)
      extends CommittedSegments {

    override def firstSegmentAfter(after: CantonTimestamp)(implicit
        tc: TraceContext
    ): Future[Option[UpdatesSegment]] =
      reader.getCommittedSegmentAfter(after)

    override def committedUpTo()(implicit tc: TraceContext): Future[Option[CantonTimestamp]] =
      reader.updateHistoryCommittedProgress.readLatestProcessedSegment.map(_.map(_.toTimestamp))

    override def updates(segment: UpdatesSegment)(implicit
        tc: TraceContext
    ): Source[TreeUpdateWithMigrationId, NotUsed] =
      Source
        .future(
          reader.getCommittedUpdateObjectsInSegment(
            segment,
            ScanStorageConfig.Encoding.ProtobufJson,
          )
        )
        .mapConcat(BulkStorageUpdateDecoder.protobufJsonObjectsInOrder)
        .flatMapConcat { key =>
          BulkStorageUpdateDecoder.decodeObject(
            key,
            // Only start the download when the object is decoded.
            Source.lazyFutureSource(() => committedConnection.readObject(key)),
            config.maxLineBytes,
            readTimeout,
          )
        }
  }

  private val readTimeout: FiniteDuration = 1.minute

  /** Up to where to load, the last loaded segment, and whether the load is
    * complete, kept in the key-value store.
    */
  final class Progress(
      reader: ProgressReader,
      loadedUpTo: Gauge[CantonTimestamp],
      override val loggerFactory: NamedLoggerFactory,
  ) extends NamedLogging {
    private[this] val kvProvider = reader.kvProvider
    import ScanKeyValueProvider.updatesSegmentCodec
    import Progress.loadBeforeCodec

    def readLoadBefore()(implicit
        tc: TraceContext,
        ec: ExecutionContext,
    ): Future[Option[TimestampWithMigrationId]] =
      readLoadBeforeKv(kvProvider)

    def persistLoadBefore(loadBefore: TimestampWithMigrationId)(implicit
        tc: TraceContext
    ): Future[Unit] =
      kvProvider.store.setValue(loadBeforeKvStoreKey, loadBefore)

    def readLastLoadedSegment()(implicit
        tc: TraceContext,
        ec: ExecutionContext,
    ): Future[Option[UpdatesSegment]] =
      kvProvider.store
        .readValueAndLogOnDecodingFailure[UpdatesSegment](lastLoadedSegmentKvStoreKey)
        .value
        .map { loaded =>
          loaded.foreach(segment => loadedUpTo.updateValue(segment.toTimestamp))
          loaded
        }

    def persistLastLoadedSegment(segment: UpdatesSegment)(implicit
        tc: TraceContext,
        ec: ExecutionContext,
    ): Future[Unit] =
      kvProvider.store
        .setValue(lastLoadedSegmentKvStoreKey, segment)
        .map(_ => loadedUpTo.updateValue(segment.toTimestamp))

    def isLoadComplete()(implicit tc: TraceContext, ec: ExecutionContext): Future[Boolean] =
      readLoadComplete(kvProvider)

    private[UpdateHistoryLoadFromBulkStorage] def markLoadComplete()(implicit
        tc: TraceContext
    ): Future[Unit] =
      kvProvider.store.setValue(loadCompleteKvStoreKey, true)

    /** From when (inclusive) the update history has no gaps: after the start
      * of the first loaded segment, or of the first one after skipped
      * segments, or from the lower bound or the end of the load when the load
      * ends with segments it did not load. None if nothing was to be loaded.
      */
    private[bulk] def readLoadedFrom()(implicit
        tc: TraceContext,
        ec: ExecutionContext,
    ): Future[Option[CantonTimestamp]] =
      readLoadedFromKv(kvProvider)

    private[UpdateHistoryLoadFromBulkStorage] def persistLoadedFrom(loadedFrom: CantonTimestamp)(
        implicit tc: TraceContext
    ): Future[Unit] =
      kvProvider.store.setValue(loadedFromKvStoreKey, loadedFrom)

    /** A complete load becomes a load up to `loadBefore` with nothing loaded
      * yet. Each step leaves a state from which a restart reopens it again.
      */
    private[UpdateHistoryLoadFromBulkStorage] def reopen(loadBefore: TimestampWithMigrationId)(
        implicit
        tc: TraceContext,
        ec: ExecutionContext,
    ): Future[Unit] =
      for {
        _ <- persistLoadBefore(loadBefore)
        _ <- kvProvider.store.deleteKey(lastLoadedSegmentKvStoreKey)
        _ <- kvProvider.store.deleteKey(loadCompleteKvStoreKey)
      } yield ()

    private[bulk] def reset()(implicit tc: TraceContext, ec: ExecutionContext): Future[Unit] =
      resetProgress(kvProvider)
  }

  object Progress {
    private[UpdateHistoryLoadFromBulkStorage] implicit val loadBeforeCodec
        : Codec[TimestampWithMigrationId] =
      deriveCodec[TimestampWithMigrationId]
  }

  private sealed abstract class State extends Product with Serializable
  private object State {
    case object Starting extends State
    final case class Loading(loadBefore: CantonTimestamp, next: Next) extends State
    case object Finished extends State
  }

  /** Where loading continues: with the first segment ending after a lower
    * bound, or after the last loaded segment.
    */
  private sealed abstract class Next extends Product with Serializable {
    def loadedUpTo: Option[CantonTimestamp]
  }
  private object Next {

    /** The first segment ending after the lower bound, read anew each time. */
    case object First extends Next {
      override def loadedUpTo: Option[CantonTimestamp] = None
    }
    final case class After(loaded: UpdatesSegment) extends Next {
      override def loadedUpTo: Option[CantonTimestamp] = Some(loaded.toTimestamp)
    }
  }

  /** Whether everything before `loadBefore` is at or before `upTo`: a segment
    * holds the updates after its start up to and including its end.
    */
  private def reaches(upTo: CantonTimestamp, loadBefore: CantonTimestamp): Boolean =
    upTo.immediateSuccessor >= loadBefore

  sealed abstract class Step extends Product with Serializable
  final case class Waiting(what: String) extends Step
  final case class WaitingForSegment(after: CantonTimestamp) extends Step
  final case class SegmentLoaded(segment: UpdatesSegment, updates: Int) extends Step
  final case class Loaded(upTo: CantonTimestamp) extends Step
  case object NothingToLoad extends Step

  /** The load was recorded as complete before this start. */
  case object AlreadyLoaded extends Step
}
