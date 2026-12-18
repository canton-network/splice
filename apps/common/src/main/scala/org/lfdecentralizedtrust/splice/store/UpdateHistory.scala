// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.store

import cats.data.{NonEmptyList, OptionT}
import cats.syntax.foldable.*
import com.daml.ledger.api.v2.TraceContextOuterClass
import com.daml.ledger.javaapi.data.codegen.{ContractId, DamlRecord}
import com.daml.ledger.javaapi.data.{CreatedEvent, Event, ExercisedEvent, Identifier, Transaction}
import com.daml.metrics.api.MetricsContext
import com.digitalasset.nonempty.NonEmpty
import com.digitalasset.nonempty.NonEmptyReturningOps.*
import com.google.protobuf.ByteString
import com.digitalasset.canton.util.HexString
import org.lfdecentralizedtrust.splice.environment.ledger.api.ReassignmentEvent.{Assign, Unassign}
import org.lfdecentralizedtrust.splice.environment.ledger.api.{
  Reassignment,
  ReassignmentEvent,
  ReassignmentUpdate,
  TransactionTreeUpdate,
  TreeUpdate,
  TreeUpdateOrOffsetCheckpoint,
}
import org.lfdecentralizedtrust.splice.environment.ParticipantAdminConnection.IMPORT_ACS_WORKFLOW_ID_PREFIX
import org.lfdecentralizedtrust.splice.store.HistoryBackfilling.{
  DestinationBackfillingInfo,
  DestinationHistory,
  SourceMigrationInfo,
}
import org.lfdecentralizedtrust.splice.store.MultiDomainAcsStore.{HasIngestionSink, IngestionFilter}
import org.lfdecentralizedtrust.splice.store.db.{
  AcsJdbcTypes,
  AcsQueries,
  AdvisoryLockIds,
  AdvisoryLocks,
  InternedStringStore,
}
import db.AsUpdateReturning.*
import org.lfdecentralizedtrust.splice.util.{
  Contract,
  DomainRecordTimeRange,
  EventId,
  LegacyOffset,
  PackageQualifiedName,
  ValueJsonCodecProtobuf as ProtobufCodec,
}
import com.digitalasset.canton.config.CantonRequireTypes.{String2066, String256M}
import com.digitalasset.canton.config.NonNegativeDuration
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.lifecycle.CloseContext
import com.digitalasset.canton.logging.{NamedLoggerFactory, NamedLogging}
import com.digitalasset.canton.logging.pretty.Pretty
import com.digitalasset.canton.logging.pretty.Pretty.{param, prettyOfClass}
import com.digitalasset.canton.resource.DbStorage
import com.digitalasset.canton.time.Clock
import com.digitalasset.canton.topology.{PartyId, SynchronizerId}
import com.digitalasset.canton.tracing.TraceContext
import slick.dbio.{DBIO, DBIOAction, Effect, NoStream}
import slick.jdbc.{GetResult, JdbcProfile}
import slick.jdbc.canton.ActionBasedSQLInterpolation.Implicits.actionBasedSQLInterpolationCanton
import com.digitalasset.canton.resource.DbStorage.Implicits.BuilderChain.toSQLActionBuilderChain
import com.digitalasset.canton.resource.DbStorage.SQLActionBuilderChain
import org.lfdecentralizedtrust.splice.store.events.SpliceCreatedEvent
import org.lfdecentralizedtrust.splice.store.ImportUpdatesBackfilling.{
  DestinationImportUpdates,
  DestinationImportUpdatesBackfillingInfo,
}
import org.lfdecentralizedtrust.splice.store.MultiDomainAcsStore.IngestionSink.IngestionStart
import org.lfdecentralizedtrust.splice.store.UpdateHistory.BackfillingRequirement
import slick.jdbc.canton.SQLActionBuilder

import java.time.{LocalDate, ZoneOffset}
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicReference
import scala.annotation.tailrec
import scala.concurrent.{ExecutionContext, Future, Promise}
import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*
import org.lfdecentralizedtrust.splice.util.FutureUnlessShutdownUtil.futureUnlessShutdownToFuture
import com.digitalasset.canton.discard.Implicits.*
import com.digitalasset.canton.util.MonadUtil
import org.apache.pekko.NotUsed
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.{Sink, Source}
import org.lfdecentralizedtrust.splice.environment.BaseLedgerConnection
import org.lfdecentralizedtrust.splice.store.db.AcsJdbcTypes.StoreMemberId
import org.lfdecentralizedtrust.splice.store.KeyValueStore.timestampCodec

import scala.util.Try

/** Stores all original daml updates visible to `updateStreamParty`.
  *
  * ==Related triggers==
  *
  * The following triggers perform long-running background tasks related to [[UpdateHistory]],
  * and must complete in the following order:
  *
  *   1. [[ScanHistoryBackfillingTrigger]] backfills missing updates from peer scan applications.
  *      Information on the progress of this backfilling process is stored in the database.
  *      See [[destinationHistory.markBackfillingComplete]] and [[destinationHistory.markImportUpdatesBackfillingComplete]].
  *   1. [[AcsSnapshotTrigger]] backfills ACS snapshots.
  */
class UpdateHistory private (
    val historyId: Long,
    storage: DbStorage,
    val domainMigrationId: Long,
    storeName: String,
    participantId: StoreMemberId,
    val updateStreamParty: PartyId,
    val backfillingRequired: BackfillingRequirement,
    internedStringStore: InternedStringStore,
    val analyzableTimeWindowDuration: NonNegativeDuration,
    override protected val loggerFactory: NamedLoggerFactory,
    enableImportUpdateBackfill: Boolean,
    metrics: HistoryMetrics,
    clock: Clock,
    partitionRunwayDays: Int,
    // After this record time, updates are stored in the partitioned table instead of legacy
    val lastLegacyRecordTime: Option[CantonTimestamp],
)(implicit
    ec: ExecutionContext,
    closeContext: CloseContext,
) extends HasIngestionSink
    with AcsJdbcTypes
    with AcsQueries
    with NamedLogging
    with AutoCloseable {

  override lazy val profile: JdbcProfile = storage.api.jdbcProfile
  private implicit val dbProfile: DbStorage.Profile = storage.profile

  import profile.api.jdbcActionExtensionMethods
  import UpdateHistory.*

  private val state = new AtomicReference[State](State.empty())

  def lastIngestedRecordTime: Option[CantonTimestamp] = state.get().lastIngestedRecordTime
  def analyzableTimeWindowIsUnlimited: Boolean = !analyzableTimeWindowDuration.duration.isFinite
  def startAnalyzableTimeWindow: Option[CantonTimestamp] =
    lastIngestedRecordTime.flatMap { latestRecordTime =>
      Option.when(analyzableTimeWindowDuration.duration.isFinite) {
        val duration = java.time.Duration.ofNanos(analyzableTimeWindowDuration.duration.toNanos)
        latestRecordTime.minus(duration)
      }
    }

  private def advanceLastIngestedRecordTime(ts: CantonTimestamp): Unit = {
    val newState = state.updateAndGet { s =>
      s.copy(lastIngestedRecordTime = Some(ts))
    }
    (for {
      lastIngestedRecordTime <- newState.lastIngestedRecordTime
    } yield metrics.UpdateHistory.latestRecordTime.updateValue(lastIngestedRecordTime)(
      MetricsContext(
        "update_stream_party" -> updateStreamParty.toProtoPrimitive,
        "store_name" -> storeName,
      )
    )).discard
  }

  def waitUntilInitialized: Future[Unit] = state.get().initialized.future

  // Returns legacy and/or partitioned table, *or neither*,
  // depending on whether the used filters would need data from one or the other.
  def historyTablesToQuery(
      tableName: String,
      atOrAfter: Option[CantonTimestamp] = None,
      before: Option[CantonTimestamp] = None,
  ): Seq[String] =
    lastLegacyRecordTime match {
      case None => Seq(tableName)
      case Some(boundary) =>
        // record time always increased monotonically across migration ids
        // in practice
        Seq(
          Option.when(atOrAfter.forall(_ <= boundary))(s"${tableName}_legacy"),
          Option.when(before.forall(_ > boundary))(tableName),
        ).flatten
    }

  def historyTableContainingRecordTime(table: String, recordTime: CantonTimestamp): String =
    if (lastLegacyRecordTime.exists(recordTime <= _)) s"${table}_legacy" else table

  def isReady: Boolean = state.get().initialized.isCompleted

  override def close(): Unit = metrics.close()

  lazy val ingestionSink: MultiDomainAcsStore.IngestionSink =
    new MultiDomainAcsStore.IngestionSink {
      override def ingestionFilter: IngestionFilter = IngestionFilter(
        primaryParty = updateStreamParty,
        includeTemplates = Seq.empty,
        includeInterfaces = Seq.empty,
        includeCreatedEventBlob = false,
      )

      override def initialize(connection: BaseLedgerConnection)(implicit
          traceContext: TraceContext,
          mat: Materializer,
      ): Future[IngestionStart] = {
        logger.info(s"Initializing update history ingestion sink for party $updateStreamParty")

        for {
          // We have to create partitions on initialization because
          // otherwise ingestion will fail until UpdateHistoryPartitionMaintenanceTrigger creates them.
          _ <- createMissingPartitions(connection, clock.now)
          _ <- storage
            .update(
              // update_history_last_ingested_offsets_pkey
              sql"""
             insert into update_history_last_ingested_offsets (history_id, migration_id)
             values ($historyId, $domainMigrationId)
             on conflict do nothing
             """.asUpdate,
              "initialize.1",
            )

          lastIngestedOffset <- storage
            .querySingle(
              // update_history_last_ingested_offsets_pkey
              sql"""
             select last_ingested_offset
             from update_history_last_ingested_offsets
             where history_id = $historyId and migration_id = $domainMigrationId
             """.as[Option[String]].headOption,
              "initialize.2",
            )
            .getOrRaise(
              new RuntimeException(s"No row for $historyId found, which was just inserted!")
            )
            .map(_.map(LegacyOffset.Api.assertFromStringToLong))
        } yield {
          state.get().initialized.trySuccess(()).discard
          lastIngestedOffset match {
            case Some(offset) =>
              logger.info(s"${description()} resumed at offset $offset")
              IngestionStart.ResumeAtOffset(offset)
            case None =>
              logger.info(s"${description()} initialized")
              // Missing updates will be later backfilled using `ScanHistoryBackfillingTrigger`.
              IngestionStart.UpdateHistoryInitAtLatestPrunedOffset
          }
        }
      }

      /** A description of this update history instance, to be used in log messages */
      private def description() =
        s"UpdateHistory(party=$updateStreamParty, participantId=$participantId, migrationId=$domainMigrationId, historyId=$historyId)"

      override def ingestAcsStreamInBatches(
          source: Source[Seq[BaseLedgerConnection.ActiveContractsItem], NotUsed],
          offset: Long,
      )(implicit tc: TraceContext, mat: Materializer): Future[Unit] = {
        logger.info(
          s"${description()} started from the ACS at offset $offset, " +
            s"but the ACS was already initialized. " +
            "This is only fine in the following cases:\n" +
            "- This is an SV node that joined late, and has thus missed past updates for the multi-hosted SV party. " +
            "In this case, the node needs to download the missing updates from other SV nodes.\n" +
            "- This is a participant starting after a hard domain migration. " +
            "In this case, all items in the ACS must come from the previous domain migration."
        )

        Future.unit
      }

      override def ingestUpdateBatch(batch: NonEmptyList[TreeUpdateOrOffsetCheckpoint])(implicit
          traceContext: TraceContext
      ): Future[Unit] = {
        MonadUtil
          .sequentialTraverse(batch.toList) { updateOrCheckpoint =>
            val offset: Long = updateOrCheckpoint.offset
            val recordTime = updateOrCheckpoint match {
              case TreeUpdateOrOffsetCheckpoint.Update(ReassignmentUpdate(reassignment), _) =>
                Some(reassignment.recordTime)
              case TreeUpdateOrOffsetCheckpoint.Update(TransactionTreeUpdate(tree), _) =>
                Some(CantonTimestamp.assertFromInstant(tree.getRecordTime))
              case TreeUpdateOrOffsetCheckpoint.Checkpoint(_) =>
                None
            }

            val timeIngestion = (future: Future[Unit]) =>
              metrics.UpdateHistory.latency
                .timeFuture(future)(
                  metrics.metricsContextFromUpdate(updateOrCheckpoint, backfilling = false)
                )

            timeIngestion {
              // Note: in theory, it's enough if this action is atomic - there should only be a single
              // ingestion sink storing updates for the given (participant, party, migrationId) tuple,
              // so there should be no concurrent updates.
              // In practice, we still want to have some protection against duplicate inserts, in case
              // the ingestion service is buggy or there are two misconfigured apps trying to ingest the same updates.
              // This is implemented with a unique index in the database schema.
              val action = readOffsetAction()
                .flatMap({
                  case None =>
                    logger.debug(
                      s"History $historyId migration $domainMigrationId ingesting None => $offset @ $recordTime"
                    )
                    for {
                      ingestedEvents <- ingestUpdateOrCheckpoint_(
                        updateOrCheckpoint,
                        domainMigrationId,
                      )
                      _ <- updateOffset(offset)
                    } yield ingestedEvents
                  case Some(lastIngestedOffset) =>
                    if (offset <= lastIngestedOffset) {
                      updateOrCheckpoint match {
                        case _: TreeUpdateOrOffsetCheckpoint.Update =>
                          logger.warn(
                            s"Update offset $offset <= last ingested offset $lastIngestedOffset for ${description()}, skipping database actions. " +
                              "This is expected if the SQL query was automatically retried after a transient database error. " +
                              "Otherwise, this is unexpected and most likely caused by two identical UpdateIngestionService instances " +
                              "ingesting into the same logical database."
                          )
                        case _: TreeUpdateOrOffsetCheckpoint.Checkpoint =>
                          // we can receive an offset equal to the last ingested and that can be safely ignore
                          if (offset < lastIngestedOffset) {
                            logger.warn(
                              s"Checkpoint offset $offset < last ingested offset $lastIngestedOffset for ${description()}, skipping database actions. " +
                                "This is expected if the SQL query was automatically retried after a transient database error. " +
                                "Otherwise, this is unexpected and most likely caused by two identical UpdateIngestionService instances " +
                                "ingesting into the same logical database."
                            )
                          }
                      }
                      DBIO.successful(IngestedEvents(0, 0))
                    } else {
                      logger.debug(
                        s"History $historyId migration $domainMigrationId ingesting $lastIngestedOffset => $offset @ $recordTime"
                      )
                      for {
                        ingestedEvents <- ingestUpdateOrCheckpoint_(
                          updateOrCheckpoint,
                          domainMigrationId,
                        )
                        _ <- updateOffset(offset)
                      } yield ingestedEvents
                    }
                })
                .transactionally

              storage
                .queryAndUpdate(action, "ingestUpdate")
                .map { ingestedEvents =>
                  recordTime.foreach(advanceLastIngestedRecordTime)
                  metrics.UpdateHistory.eventCount.inc(ingestedEvents.numCreatedEvents)(
                    MetricsContext("event_type" -> "created")
                  )
                  metrics.UpdateHistory.eventCount.inc(ingestedEvents.numExercisedEvents)(
                    MetricsContext("event_type" -> "exercised")
                  )
                }
            }
          }
          .map(_ => ())
      }

      private def updateOffset(offset: Long): DBIOAction[?, NoStream, Effect.Write] =
        // update_history_last_ingested_offsets_pkey
        sqlu"""
        update update_history_last_ingested_offsets
        set last_ingested_offset = ${lengthLimited(LegacyOffset.Api.fromLong(offset))}
        where history_id = $historyId and migration_id = $domainMigrationId
      """
    }

  def createPartitions(firstDay: LocalDate)(implicit
      tc: TraceContext
  ): Future[Unit] = {
    def startOf(d: LocalDate) =
      CantonTimestamp.assertFromInstant(d.atStartOfDay(ZoneOffset.UTC).toInstant)

    val tableSuffix = firstDay.format(DateTimeFormatter.BASIC_ISO_DATE)
    val start = startOf(firstDay)
    val end = startOf(firstDay.plusDays(1))

    storage
      .queryAndUpdate(
        // CREATE TABLE is transactional, so the partitions of all tables are created atomically.
        // The lock makes concurrent callers wait for each other instead of failing.
        AdvisoryLocks.withBlockingTransactionalLock(
          profile,
          AdvisoryLockIds.createUpdateHistoryPartitionStatement,
          DBIO.seq(PartitionedTables.map { table =>
            val partition = s"${table}_$tableSuffix"
            // This is safe because withBlockingTransactionalLock ensures all 3 statements happen together.
            sql"select exists (select 1 from pg_inherits where inhrelid = to_regclass('#$partition'))"
              .as[Boolean]
              .head
              .flatMap { alreadyAttached =>
                if (alreadyAttached) DBIO.unit
                else {
                  for {
                    _ <-
                      sqlu"create table if not exists #$partition (like #$table including defaults including constraints)"
                    _ <-
                      sqlu"alter table #$table attach partition #$partition for values from (#${start.toMicros}) to (#${end.toMicros})"
                  } yield ()
                }
              }
          }*),
        ),
        "createPartitions",
      )
      .map { _ =>
        metrics.UpdateHistory.partitionRunwayEnd.updateValue(_.max(end))
      }
  }

  def dropPartitions(day: LocalDate)(implicit tc: TraceContext): Future[Unit] = {
    val tableSuffix = day.format(DateTimeFormatter.BASIC_ISO_DATE)
    storage.queryAndUpdate(
      AdvisoryLocks.withDdlLock(
        AdvisoryLocks.withSessionLock(
          AdvisoryLockIds.createUpdateHistoryPartitionStatement,
          DBIO.seq(PartitionedTables.map { table =>
            val partition = s"${table}_$tableSuffix"
            for {
              detachPending <-
                sql"select inhdetachpending from pg_inherits where inhrelid = to_regclass('#$partition')"
                  .as[Boolean]
                  .headOption
              _ <- detachPending match {
                case Some(false) =>
                  sqlu"alter table #$table detach partition #$partition concurrently"
                case Some(true) => sqlu"alter table #$table detach partition #$partition finalize"
                case None => DBIO.successful(0)
              }
              _ <- sqlu"drop table if exists #$partition"
            } yield ()
          }*),
        )
      ),
      "dropPartitions",
    )
  }

  def listDatesWithAnyPartition()(implicit tc: TraceContext): Future[Set[LocalDate]] = {
    val partitionName = s"(?:${PartitionedTables.mkString("|")})_(\\d{8})".r
    storage
      .query(
        sql"""
          select c.relname
          from pg_class c
          join pg_namespace n on n.oid = c.relnamespace
          where n.nspname = current_schema
            and c.relkind = 'r'
            and c.relname like 'update_history_%'
        """.as[String],
        "listDatesWithAnyPartition",
      )
      .map(_.collect { case partitionName(day) =>
        LocalDate.parse(day, DateTimeFormatter.BASIC_ISO_DATE)
      }.toSet)
  }

  def legacyTablesExist()(implicit tc: TraceContext): Future[Boolean] =
    UpdateHistory
      .filterExistingTables(PartitionedTables.map(UpdateHistory.legacyTableName), storage)
      .map(_.nonEmpty)

  def readLastIngestedRecordTime()(implicit
      tc: TraceContext
  ): Future[Option[CantonTimestamp]] = {
    val updateTables = UpdateHistory.updateTables
    val legacyTables = updateTables.map(UpdateHistory.legacyTableName)
    for {
      // These might not exist after pruning
      existingLegacyTables <- UpdateHistory.filterExistingTables(legacyTables, storage)
      result <- UpdateHistory.readLastIngestedRecordTime(
        updateTables ++ existingLegacyTables,
        historyId,
        domainMigrationId,
        storage,
      )
    } yield result
  }

  def listDatesWithAllPartitions()(implicit tc: TraceContext): Future[Set[LocalDate]] = {
    def partitionDay(parent: String, child: String): LocalDate = {
      val dateSuffix = child.stripPrefix(s"${parent}_")
      // the dates MUST be parseable
      Try(LocalDate.parse(dateSuffix, DateTimeFormatter.BASIC_ISO_DATE)).getOrElse(
        throw io.grpc.Status.INTERNAL
          .withDescription(s"Failed to parse date suffix from $child")
          .asRuntimeException()
      )
    }

    storage
      .query(
        // catalog: pg_inherits, pg_class
        sql"""
          select parent.relname, child.relname
          from pg_inherits i
          join pg_class parent on parent.oid = i.inhparent
          join pg_class child on child.oid = i.inhrelid
          join pg_namespace n on n.oid = parent.relnamespace
          where n.nspname = current_schema
            and parent.relname in (#${PartitionedTables.map(t => s"'$t'").mkString(", ")})
        """.as[(String, String)],
        "listPartitionDays",
      )
      .map { rows =>
        val dateToTablesWithPartition = rows.groupMap { case (parent, child) =>
          partitionDay(parent, child)
        } { case (parent, _) =>
          parent
        }

        dateToTablesWithPartition
          .filter { case (date, tablesWithPartition) =>
            val diffWithExpected = PartitionedTables.diff(tablesWithPartition)
            if (diffWithExpected.nonEmpty) {
              logger.warn(
                s"Bug: Date $date is missing partitions for $diffWithExpected. This means that createPartitions is broken. It will be re-created."
              )
              false
            } else true
          }
          .keys
          .toSet
      }
  }

  def analyzePartitionedTables()(implicit tc: TraceContext): Future[Unit] =
    for {
      serverVersion <- storage.query(
        sql"select current_setting('server_version_num')::int".as[Int].head,
        "serverVersionNum",
      )
      analyze = analyzeCommand(serverVersion)
      _ <- storage.update(
        DBIO.sequence(PartitionedTables.map(table => sqlu"#$analyze #$table")).map(_ => ()),
        "analyzePartitionedTables",
      )
    } yield ()

  def missingPartitionDays(now: CantonTimestamp)(implicit
      tc: TraceContext
  ): Future[Seq[LocalDate]] =
    partitionDays(now, Future.successful(now)).map(_.missing)

  def createMissingPartitions(connection: BaseLedgerConnection, now: CantonTimestamp)(implicit
      tc: TraceContext,
      mat: Materializer,
  ): Future[Seq[LocalDate]] =
    for {
      days <- partitionDays(now, firstRecordTimeToIngest(connection))
      _ <- MonadUtil.sequentialTraverse(days.missing)(createPartitions)
      _ <-
        if (days.missing.isEmpty) Future.unit
        else {
          logger.info(s"Created update history partitions for ${days.missing.mkString(", ")}")
          analyzePartitionedTables()
        }
    } yield {
      val runwayEnd =
        UpdateHistory.partitionRunwayEnd(days.existing ++ days.missing, dayOf(now))
      metrics.UpdateHistory.partitionRunwayEnd.updateValue(_.max(runwayEnd))
      days.missing
    }

  private def partitionDays(
      now: CantonTimestamp,
      firstRecordTimeIfNothingIngested: => Future[CantonTimestamp],
  )(implicit tc: TraceContext): Future[UpdateHistory.PartitionDays] =
    for {
      lastRecordTimeIngested <- readLastIngestedRecordTime()
      existing <- listDatesWithAllPartitions()
      firstRecordTime <- lastRecordTimeIngested match {
        case Some(last) => Future.successful(last)
        case None => firstRecordTimeIfNothingIngested
      }
    } yield {
      val lastDay = dayOf(now.plus(java.time.Duration.ofDays(partitionRunwayDays.toLong)))
      val missing = Iterator
        .iterate(dayOf(firstRecordTime))(_.plusDays(1))
        .takeWhile(!_.isAfter(lastDay))
        .filterNot(existing.contains)
        .toSeq
      UpdateHistory.PartitionDays(existing, missing)
    }

  private def firstRecordTimeToIngest(connection: BaseLedgerConnection)(implicit
      tc: TraceContext,
      mat: Materializer,
  ): Future[CantonTimestamp] = {
    for {
      latestPrunedOffset <- connection.latestPrunedOffset()
      first <- connection
        .updates(beginOffset = latestPrunedOffset, ingestionSink.ingestionFilter)
        .map(_.updateOrCheckpoint)
        .collect {
          case TreeUpdateOrOffsetCheckpoint.Update(ReassignmentUpdate(reassignment), _) =>
            reassignment.recordTime
          case TreeUpdateOrOffsetCheckpoint.Update(TransactionTreeUpdate(tree), _) =>
            CantonTimestamp.assertFromInstant(tree.getRecordTime)
        }
        .runWith(Sink.head)
    } yield first
  }

  private def dayOf(ts: CantonTimestamp): LocalDate =
    LocalDate.ofInstant(ts.toInstant, ZoneOffset.UTC)

  private def ingestUpdateOrCheckpoint_(
      updateOrCheckpoint: TreeUpdateOrOffsetCheckpoint,
      migrationId: Long,
  )(implicit tc: TraceContext): DBIOAction[IngestedEvents, NoStream, Effect.Read & Effect.Write] = {
    updateOrCheckpoint match {
      case TreeUpdateOrOffsetCheckpoint.Update(update, _) =>
        ingestUpdate_(update, migrationId)
      case TreeUpdateOrOffsetCheckpoint.Checkpoint(_) => DBIO.successful(IngestedEvents(0, 0))
    }
  }

  private def ingestUpdate_(
      update: TreeUpdate,
      migrationId: Long,
  )(implicit tc: TraceContext): DBIOAction[IngestedEvents, NoStream, Effect.Read & Effect.Write] = {
    update match {
      case ReassignmentUpdate(reassignment) =>
        ingestReassignment(reassignment, migrationId).map(_ => IngestedEvents(0, 0))
      case TransactionTreeUpdate(tree) =>
        ingestTransactionTree(tree, migrationId)
    }
  }

  private def ingestReassignment(
      reassignment: Reassignment[ReassignmentEvent],
      migrationId: Long,
  )(implicit tc: TraceContext): DBIOAction[?, NoStream, Effect.Write] = {
    reassignment match {
      case Reassignment(_, _, _, event: ReassignmentEvent.Assign) =>
        ingestAssignment(reassignment, event, migrationId)
      case Reassignment(_, _, _, event: ReassignmentEvent.Unassign) =>
        ingestUnassignment(reassignment, event, migrationId)
    }
  }

  private def ingestUnassignment(
      reassignment: Reassignment[?],
      event: ReassignmentEvent.Unassign,
      migrationId: Long,
  ): DBIOAction[?, NoStream, Effect.Write] = {
    val safeUpdateId = lengthLimited(reassignment.updateId)
    val safeRecordTime = reassignment.recordTime
    val safeParticipantOffset = lengthLimited(LegacyOffset.Api.fromLong(reassignment.offset))
    val safeUnassignId = lengthLimited(event.unassignId)
    val safeContractId = lengthLimited(event.contractId.contractId)
    metrics.UpdateHistory.unassignments.mark()
    // insert, deduplicated by updt_hist_unas_hi_mi_ui_u
    sqlu"""
      insert into update_history_unassignments(
        history_id,update_id,record_time,
        participant_offset,domain_id,migration_id,
        reassignment_counter,target_domain,
        reassignment_id,submitter,
        contract_id
      )
      values (
        $historyId, $safeUpdateId, $safeRecordTime,
        $safeParticipantOffset, ${event.source}, $migrationId,
        ${event.counter}, ${event.target},
        $safeUnassignId, ${event.submitter},
        $safeContractId
      )
    """
  }

  private def ingestAssignment(
      reassignment: Reassignment[?],
      event: ReassignmentEvent.Assign,
      migrationId: Long,
  )(implicit tc: TraceContext): DBIOAction[?, NoStream, Effect.Write] = {
    val safeUpdateId = lengthLimited(reassignment.updateId)
    val safeRecordTime = reassignment.recordTime
    val safeParticipantOffset = lengthLimited(LegacyOffset.Api.fromLong(reassignment.offset))
    val safeUnassignId = lengthLimited(event.unassignId)
    val safeContractId = lengthLimited(event.createdEvent.getContractId)
    val safeEventId = lengthLimited(
      EventId.prefixedFromUpdateIdAndNodeId(reassignment.updateId, event.createdEvent.getNodeId)
    )
    val templateId = event.createdEvent.getTemplateId
    val templateIdModuleName = lengthLimited(templateId.getModuleName)
    val templateIdEntityName = lengthLimited(templateId.getEntityName)
    val templateIdPackageId = lengthLimited(templateId.getPackageId)
    val safePackageName = lengthLimited(event.createdEvent.getPackageName)
    val createArguments =
      String256M.tryCreate(ProtobufCodec.serializeValue(event.createdEvent.getArguments))
    // Contract keys are not stored, as they can be computed from the contract payload. Scan's HTTP API
    // does not expose them, and storing them would make the history of an SV that ingests an update
    // differ from the history of an SV that backfills the same update through that API.
    val contractKey = Option.empty[String256M]
    val safeCreatedAt = CantonTimestamp.assertFromInstant(event.createdEvent.createdAt)
    val safeSignatories = event.createdEvent.getSignatories.asScala.toSeq.map(lengthLimited)
    val safeObservers = event.createdEvent.getObservers.asScala.toSeq.map(lengthLimited)
    metrics.UpdateHistory.assignments.mark()
    for {
      interned <- DBIO.from(internEventStrings(templateId, event.createdEvent.getPackageName))
      // insert, deduplicated by updt_hist_assi_hi_mi_ui_u
      result <- sqlu"""
      insert into update_history_assignments(
        history_id,update_id,record_time,
        participant_offset,domain_id,migration_id,
        reassignment_counter,source_domain,
        reassignment_id,submitter,
        contract_id, event_id, created_at,
        template_id_package_id, template_id_module_name, template_id_entity_name,
        package_name, create_arguments,
        signatories, observers, contract_key,
        template_id_package_id_interned, template_id_module_name_interned, template_id_entity_name_interned,
        package_name_interned
      )
      values (
        $historyId, $safeUpdateId, $safeRecordTime,
        $safeParticipantOffset, ${event.target}, $migrationId,
        ${event.counter}, ${event.source},
        $safeUnassignId, ${event.submitter},
        $safeContractId, $safeEventId, $safeCreatedAt,
        $templateIdPackageId, $templateIdModuleName, $templateIdEntityName,
        $safePackageName, $createArguments::jsonb,
        $safeSignatories, $safeObservers, $contractKey::jsonb,
        ${interned.templateIdPackageId}, ${interned.templateIdModuleName}, ${interned.templateIdEntityName},
        ${interned.packageName}
      )
    """
    } yield result
  }

  private def ingestTransactionTree(
      tree: Transaction,
      migrationId: Long,
  )(implicit tc: TraceContext): DBIOAction[IngestedEvents, NoStream, Effect.Read & Effect.Write] = {
    metrics.UpdateHistory.transactionsTrees.mark()
    insertTransactionUpdateRow(tree, migrationId)
      .flatMap(updateRowId => {
        // Note: the order of elements in the eventsById map doesn't matter, and is not preserved here.
        // The order of elements in the rootEventIds and childEventIds lists DOES matter, and needs to be preserved.
        DBIOAction.seq[Effect.Write](
          tree.getEventsById.values().asScala.toSeq.map {
            case created: CreatedEvent =>
              insertCreateEventRow(tree.getUpdateId, created, tree, migrationId, updateRowId)
            case exercised: ExercisedEvent =>
              insertExerciseEventRow(
                tree.getUpdateId,
                exercised,
                tree,
                migrationId,
                updateRowId,
                tree.getChildNodeIds(exercised).asScala.toSeq.map(_.intValue()),
              )
            case e =>
              throw new RuntimeException(s"Unsupported event type: $e")
          }*
        )
      })
      .map(_ => IngestedEvents.eventCount(Seq(tree)))
  }

  private def insertTransactionUpdateRow(
      tree: Transaction,
      migrationId: Long,
  ): DBIOAction[Long, NoStream, Effect.Read & Effect.Write] = {
    val safeUpdateId = lengthLimited(tree.getUpdateId)
    val safeRecordTime = CantonTimestamp.assertFromInstant(tree.getRecordTime)
    val safeParticipantOffset = lengthLimited(LegacyOffset.Api.fromLong(tree.getOffset))
    val safeSynchronizerId = lengthLimited(tree.getSynchronizerId)
    val safeEffectiveAt = CantonTimestamp.assertFromInstant(tree.getEffectiveAt)
    val safeRootEventIds = tree.getRootNodeIds.asScala.toSeq
      .map(EventId.prefixedFromUpdateIdAndNodeId(tree.getUpdateId, _))
      .map(lengthLimited)
    val safeWorkflowId = lengthLimited(tree.getWorkflowId)
    val safeCommandId = lengthLimited(tree.getCommandId)
    val safeExternalTransactionHash: Option[Array[Byte]] = sanitizedExtTxnHash(
      tree.getTransactionHash
    )

    import storage.DbStorageConverters.setParameterOptionalByteArray

    // insert, deduplicated by updt_hist_tran_hi_mi_ui_u
    (sql"""
      insert into update_history_transactions(
        history_id, update_id, record_time,
        participant_offset, domain_id, migration_id,
        effective_at, root_event_ids, workflow_id, command_id, external_transaction_hash
      )
      values (
        $historyId, $safeUpdateId, $safeRecordTime,
        $safeParticipantOffset, $safeSynchronizerId, $migrationId,
        $safeEffectiveAt, $safeRootEventIds, $safeWorkflowId, $safeCommandId, $safeExternalTransactionHash
      )
      returning row_id
    """.asUpdateReturning[Long].head)
  }

  private def insertCreateEventRow(
      updateId: String,
      event: CreatedEvent,
      tree: Transaction,
      migrationId: Long,
      updateRowId: Long,
  )(implicit tc: TraceContext): DBIOAction[?, NoStream, Effect.Write] = {
    val safeEventId = lengthLimited(
      EventId.prefixedFromUpdateIdAndNodeId(updateId, event.getNodeId)
    )
    val safeContractId = lengthLimited(event.getContractId)
    val templateId = event.getTemplateId
    val templateIdModuleName = lengthLimited(templateId.getModuleName)
    val templateIdEntityName = lengthLimited(templateId.getEntityName)
    val templateIdPackageId = lengthLimited(templateId.getPackageId)
    val safePackageName = lengthLimited(event.getPackageName)
    val createArguments = String256M.tryCreate(ProtobufCodec.serializeValue(event.getArguments))
    // Contract keys are not stored, as they can be computed from the contract payload. Scan's HTTP API
    // does not expose them, and storing them would make the history of an SV that ingests an update
    // differ from the history of an SV that backfills the same update through that API.
    val contractKey = Option.empty[String256M]
    val safeCreatedAt = CantonTimestamp.assertFromInstant(event.createdAt)
    val safeSignatories = event.getSignatories.asScala.toSeq.map(lengthLimited)
    val safeObservers = event.getObservers.asScala.toSeq.map(lengthLimited)
    val recordTime = CantonTimestamp.assertFromInstant(tree.getRecordTime)
    val safeUpdateId = lengthLimited(tree.getUpdateId)
    val safeDomainId = lengthLimited(tree.getSynchronizerId)

    for {
      interned <- DBIO.from(internEventStrings(templateId, event.getPackageName))
      // insert, no unique index on the partitioned creates, deduplicated by the transaction insert
      result <- sqlu"""
      insert into update_history_creates(
        history_id, event_id, update_row_id,
        contract_id, created_at,
        template_id_package_id, template_id_module_name, template_id_entity_name,
        package_name, create_arguments, signatories, observers,
        contract_key,
        record_time, update_id, domain_id, migration_id,
        template_id_package_id_interned, template_id_module_name_interned, template_id_entity_name_interned,
        package_name_interned
      )
      values (
        $historyId, $safeEventId, $updateRowId,
        $safeContractId, $safeCreatedAt,
        $templateIdPackageId, $templateIdModuleName, $templateIdEntityName,
        $safePackageName, $createArguments::jsonb, $safeSignatories, $safeObservers,
        $contractKey::jsonb,
        $recordTime, $safeUpdateId, $safeDomainId, $migrationId,
        ${interned.templateIdPackageId}, ${interned.templateIdModuleName}, ${interned.templateIdEntityName},
        ${interned.packageName}
      )
    """
    } yield result
  }

  // This does not need to be transactional with the rest of the transactions in UpdateHistory
  private def internEventStrings(
      identifier: Identifier,
      packageName: String,
  )(implicit
      tc: TraceContext
  ): Future[InternedEventStrings] =
    for {
      templateIdPackageId <- internedStringStore.getOrIntern(identifier.getPackageId)
      templateIdModuleName <- internedStringStore.getOrIntern(identifier.getModuleName)
      templateIdEntityName <- internedStringStore.getOrIntern(identifier.getEntityName)
      packageNameInterned <- internedStringStore.getOrIntern(packageName)
    } yield InternedEventStrings(
      templateIdPackageId,
      templateIdModuleName,
      templateIdEntityName,
      packageNameInterned,
    )

  private def internInterfaceId(interfaceId: Identifier)(implicit
      tc: TraceContext
  ): Future[InternedIdentifier] =
    for {
      packageId <- internedStringStore.getOrIntern(interfaceId.getPackageId)
      moduleName <- internedStringStore.getOrIntern(interfaceId.getModuleName)
      entityName <- internedStringStore.getOrIntern(interfaceId.getEntityName)
    } yield InternedIdentifier(packageId, moduleName, entityName)

  private def insertExerciseEventRow(
      updateId: String,
      event: ExercisedEvent,
      tree: Transaction,
      migrationId: Long,
      updateRowId: Long,
      childNodeids: Seq[Int],
  )(implicit tc: TraceContext): DBIOAction[?, NoStream, Effect.Write] = {
    val safeEventId = lengthLimited(
      EventId.prefixedFromUpdateIdAndNodeId(updateId, event.getNodeId)
    )
    val safeChoice = lengthLimited(event.getChoice)
    val safeContractId = lengthLimited(event.getContractId)
    val safeChildEventIds = childNodeids
      .map(EventId.prefixedFromUpdateIdAndNodeId(updateId, _))
      .map(lengthLimited)
    val templateId = event.getTemplateId
    val templateIdModuleName = lengthLimited(templateId.getModuleName)
    val templateIdEntityName = lengthLimited(templateId.getEntityName)
    val templateIdPackageId = lengthLimited(templateId.getPackageId)
    val safePackageName = lengthLimited(event.getPackageName)
    val choiceArguments =
      String256M.tryCreate(ProtobufCodec.serializeValue(event.getChoiceArgument))
    val exerciseResult =
      String256M.tryCreate(ProtobufCodec.serializeValue(event.getExerciseResult))
    val safeActingParties = event.getActingParties.asScala.toSeq.map(lengthLimited)
    val interfaceId = event.getInterfaceId.toScala
    val interfaceIdModuleName = interfaceId.map(i => lengthLimited(i.getModuleName))
    val interfaceIdEntityName = interfaceId.map(i => lengthLimited(i.getEntityName))
    val interfaceIdPackageId = interfaceId.map(i => lengthLimited(i.getPackageId))
    val recordTime = CantonTimestamp.assertFromInstant(tree.getRecordTime)
    val safeUpdateId = lengthLimited(tree.getUpdateId)
    val safeDomainId = lengthLimited(tree.getSynchronizerId)

    for {
      interned <- DBIO.from(internEventStrings(templateId, event.getPackageName))
      choiceInterned <- DBIO.from(internedStringStore.getOrIntern(event.getChoice))
      interfaceIdInterned <- DBIO.sequenceOption(
        interfaceId.map(id => DBIO.from(internInterfaceId(id)))
      )
      // insert, no unique index on the partitioned exercises, deduplicated by the transaction insert
      result <- sqlu"""
      insert into update_history_exercises(
        history_id, event_id, update_row_id,
        child_event_ids, choice,
        template_id_package_id, template_id_module_name, template_id_entity_name,
        contract_id, consuming,
        package_name, argument, result,
        acting_parties,
        interface_id_package_id, interface_id_module_name, interface_id_entity_name,
        record_time, update_id, domain_id, migration_id,
        template_id_package_id_interned, template_id_module_name_interned, template_id_entity_name_interned,
        package_name_interned, choice_interned,
        interface_id_package_id_interned, interface_id_module_name_interned, interface_id_entity_name_interned
      )
      values (
        $historyId, $safeEventId, $updateRowId,
        $safeChildEventIds, $safeChoice,
        $templateIdPackageId, $templateIdModuleName, $templateIdEntityName,
        $safeContractId, ${event.isConsuming},
        $safePackageName, $choiceArguments::jsonb, $exerciseResult::jsonb,
        $safeActingParties,
        $interfaceIdPackageId, $interfaceIdModuleName, $interfaceIdEntityName,
        $recordTime, $safeUpdateId, $safeDomainId, $migrationId,
        ${interned.templateIdPackageId}, ${interned.templateIdModuleName}, ${interned.templateIdEntityName},
        ${interned.packageName}, $choiceInterned,
        ${interfaceIdInterned.map(_.packageId)}, ${interfaceIdInterned.map(
          _.moduleName
        )}, ${interfaceIdInterned.map(_.entityName)}
      )
    """
    } yield result
  }

  /** Deletes all ACS snapshots with a record time after the given time.
    *
    * Note: ACS snapshots are managed by [[AcsSnapshotStore]] which is part of the scan app
    * and depends on this store. In theory this method should be implemented there.
    *
    * However, due to foreign key constraints, we need to delete acs snapshots before we can delete
    * updates referenced by the snapshots, and this store deletes updates as part of its initialization.
    * To avoid orchestrating store initialization, we simply implement this method here.
    * This works because all apps use the same database schema.
    */
  def deleteAcsSnapshotsAfter(
      historyId: Long,
      migrationId: Long,
      recordTime: CantonTimestamp,
  )(implicit tc: TraceContext): Future[Unit] = {
    logger.info(
      s"Deleting ACS snapshots for history $historyId with migration $migrationId and recordTime > $recordTime"
    )
    val deleteAction = for {
      dataToDelete <-
        // acs_snapshot_pkey
        sql"""
          delete from acs_snapshot
          where history_id = $historyId and migration_id = $migrationId and snapshot_record_time > $recordTime
          returning first_row_id, last_row_id
        """.asUpdateReturning[(Long, Long)]
      expectedDataRows = dataToDelete.foldLeft(0L)((total, r) => total + (r._2 - r._1 + 1))
      _ = logger.info(
        s"Deleted ${dataToDelete.size} rows from acs_snapshot, expecting to delete $expectedDataRows rows from acs_snapshot_data"
      )
      deletedDataRows <- DBIO.traverse(dataToDelete) { case (first_row, last_row) =>
        // acs_snapshot_data_pkey
        sqlu"""
          delete from acs_snapshot_data
          where row_id between $first_row and $last_row
        """
      }
      _ = logger.info(
        s"Deleted ${deletedDataRows.sum} rows from acs_snapshot_data"
      )
    } yield ()

    storage
      .queryAndUpdate(
        deleteAction.transactionally,
        "deleteAcsSnapshotsAfter",
      )
  }

  /** Deletes all updates on the given domain with a record time before the given time.
    * Does not need to touch legacy tables, because this is only relevant for joining SVs.
    * Those will never have any data in legacy tables.
    */
  def deleteUpdatesBefore(
      synchronizerId: SynchronizerId,
      migrationId: Long,
      recordTime: CantonTimestamp,
  )(implicit tc: TraceContext): Future[Unit] = {
    logger.info(
      s"Deleting updates before $recordTime on domain $synchronizerId from store $storeName with id $historyId"
    )
    deleteUpdatesWhere(sql"""
      domain_id = $synchronizerId and
      migration_id = $migrationId and
      history_id = $historyId and
      record_time < $recordTime""")
  }

  /** Deletes the updates of all synchronizers that have a record time before
    * `before.timestamp` and a migration id up to and including
    * `before.migrationId`. The import updates of later migration ids, which
    * have the minimal record time, stay. Like [[deleteUpdatesBefore]], only
    * from the partitioned tables.
    */
  def deleteEarlierUpdates(
      before: TimestampWithMigrationId
  )(implicit tc: TraceContext): Future[Unit] = {
    logger.info(
      s"Deleting updates before ${before.timestamp} of migrations up to ${before.migrationId} from store $storeName with id $historyId"
    )
    // Partition pruning on record_time limits it to the partitions before
    // before.timestamp. In each, an index on (history_id, migration_id, ...)
    // finds the rows, or, in a partition whose rows of this history all go,
    // any index on history_id.
    deleteUpdatesWhere(sql"""
      history_id = $historyId and
      migration_id <= ${before.migrationId} and
      record_time < ${before.timestamp}""")
  }

  private def deleteUpdatesWhere(
      filterCondition: SQLActionBuilder
  )(implicit tc: TraceContext): Future[Unit] = {
    val deleteAction = for {
      numCreates <- (
        sql"delete from update_history_creates where " ++ filterCondition
      ).toActionBuilder.asUpdate
      numExercises <- (
        sql"delete from update_history_exercises where " ++ filterCondition
      ).toActionBuilder.asUpdate
      numTransactions <- (
        sql"delete from update_history_transactions where " ++ filterCondition
      ).toActionBuilder.asUpdate
      numAssignments <- (
        sql"delete from update_history_assignments where " ++ filterCondition
      ).toActionBuilder.asUpdate
      numUnassignments <- (
        sql"delete from update_history_unassignments where " ++ filterCondition
      ).toActionBuilder.asUpdate
    } yield (numCreates, numExercises, numTransactions, numAssignments, numUnassignments)

    for {
      (numCreates, numExercises, numTransactions, numAssignments, numUnassignments) <- storage
        .update(
          deleteAction.transactionally,
          "deleteUpdatesForTable",
        )
    } yield (
      logger.info(
        s"Deleted $numCreates creates, $numExercises exercises, $numTransactions transactions, $numAssignments assignments, " +
          s"and $numUnassignments unassignments from store $storeName with id $historyId"
      )
    )
  }

  private def afterFilters(
      afterO: Option[TimestampWithMigrationId],
      includeImportUpdates: Boolean,
  ): NonEmptyList[UpdatesFilter] = {
    val gtMin = if (includeImportUpdates) ">=" else ">"
    val minAtOrAfter =
      if (includeImportUpdates) CantonTimestamp.MinValue
      else CantonTimestamp.MinValue.immediateSuccessor
    afterO match {
      case None =>
        NonEmptyList.of(
          UpdatesFilter(
            sql"migration_id >= 0 and record_time #$gtMin ${CantonTimestamp.MinValue}",
            atOrAfter = Some(minAtOrAfter),
          )
        )
      case Some(TimestampWithMigrationId(afterRecordTime, afterMigrationId)) =>
        // This makes it so that the two queries use updt_hist_tran_hi_mi_rt_di,
        NonEmptyList.of(
          UpdatesFilter(
            sql"migration_id = ${afterMigrationId} and record_time > ${afterRecordTime} ",
            atOrAfter = Some(afterRecordTime.immediateSuccessor),
          ),
          UpdatesFilter(
            sql"migration_id > ${afterMigrationId} and record_time #$gtMin ${CantonTimestamp.MinValue}",
            atOrAfter = Some(minAtOrAfter),
          ),
        )
    }
  }

  private def beforeFilters(
      migrationId: Long,
      synchronizerId: SynchronizerId,
      beforeRecordTime: CantonTimestamp,
      atOrAfterRecordTimeO: Option[CantonTimestamp],
  ): NonEmptyList[UpdatesFilter] = {
    atOrAfterRecordTimeO match {
      case None =>
        NonEmptyList.of(
          // Uses `> CantonTimestamp.MinValue` to exclude import updates
          UpdatesFilter(
            sql"""migration_id = $migrationId and
                domain_id = $synchronizerId and
                record_time < $beforeRecordTime and
                record_time > ${CantonTimestamp.MinValue}""",
            atOrAfter = Some(CantonTimestamp.MinValue.immediateSuccessor),
            before = Some(beforeRecordTime),
          )
        )
      case Some(atOrAfterRecordTime) =>
        NonEmptyList.of(
          UpdatesFilter(
            sql"""migration_id = $migrationId and
                domain_id = $synchronizerId and
                record_time < $beforeRecordTime and
                record_time >= ${atOrAfterRecordTime}
                """,
            atOrAfter = Some(atOrAfterRecordTime),
            before = Some(beforeRecordTime),
          )
        )
    }

  }

  private def updatesQuery(
      table: String,
      filters: NonEmptyList[UpdatesFilter],
      orderBy: SQLActionBuilder,
      limit: Limit,
      makeSubQuery: (String, SQLActionBuilderChain) => SQLActionBuilderChain,
  ): Option[SQLActionBuilderChain] = {
    val subQueries = filters.toList.flatMap { filter =>
      historyTablesToQuery(table, filter.atOrAfter, filter.before).map { t =>
        makeSubQuery(t, SQLActionBuilderChain(filter.sql))
      }
    }
    subQueries match {
      case Nil => None
      case single :: Nil => Some(single)
      case first :: rest =>
        // Using an OR in a query might cause the query planner to do a Seq scan,
        // whereas using a union all makes it so that the individual queries use the right index,
        // and are merged via Merge Append.
        val unionAll = rest.foldLeft(first)(_ ++ sql" union all " ++ _)

        Some(
          sql"select * from (" ++ unionAll ++ sql") all_queries " ++
            sql"order by " ++ orderBy ++ sql" limit ${limit.limit}"
        )
    }
  }

  private def getTxUpdates(
      filters: NonEmptyList[UpdatesFilter],
      orderBy: SQLActionBuilder,
      limit: Limit,
  )(implicit tc: TraceContext): Future[Seq[TreeUpdateWithMigrationId]] = {
    def makeSubQuery(table: String, afterFilter: SQLActionBuilderChain): SQLActionBuilderChain = {
      // after filters: updt_hist_tran_hi_mi_rt_di(_legacy), before filters: updt_hist_tran_hi_mi_di_rt(_legacy)
      sql"""
      (select
        row_id,
        update_id,
        record_time,
        participant_offset,
        domain_id,
        migration_id,
        effective_at,
        root_event_ids,
        workflow_id,
        command_id,
        external_transaction_hash
      from #$table
      where
        history_id = $historyId and """ ++ afterFilter ++
        sql" order by " ++ orderBy ++ sql" limit ${limit.limit})"
    }

    for {
      rows <- updatesQuery(
        "update_history_transactions",
        filters,
        orderBy,
        limit,
        makeSubQuery,
      ) match {
        case None => Future.successful(Vector.empty[SelectFromTransactions])
        case Some(finalQuery) =>
          storage.query(
            finalQuery.toActionBuilder.as[SelectFromTransactions],
            "getTxUpdates",
          ): Future[
            Vector[SelectFromTransactions]
          ]
      }
      creates <- queryCreateEvents(rows)
      exercises <- queryExerciseEvents(rows)
    } yield {
      rows.map { row =>
        TreeUpdateWithMigrationId(
          decodeTransaction(
            row,
            creates.getOrElse(row.rowId, Seq.empty),
            exercises.getOrElse(row.rowId, Seq.empty),
          ),
          row.migrationId,
        )
      }
    }
  }

  private def getAssignmentUpdates(
      filters: NonEmptyList[UpdatesFilter],
      orderBy: SQLActionBuilder,
      limit: Limit,
  )(implicit tc: TraceContext): Future[Seq[TreeUpdateWithMigrationId]] = {

    def makeSubQuery(table: String, afterFilter: SQLActionBuilderChain): SQLActionBuilderChain = {
      // after filters: updt_hist_assi_hi_mi_rt_di(_legacy), before filters: updt_hist_assi_hi_mi_di_rt(_legacy)
      sql"""
    (select
      update_id,
      record_time,
      participant_offset,
      domain_id,
      migration_id,
      reassignment_counter,
      source_domain,
      reassignment_id,
      submitter,
      contract_id,
      event_id,
      created_at,
      template_id_package_id,
      template_id_module_name,
      template_id_entity_name,
      package_name,
      create_arguments,
      signatories,
      observers,
      contract_key
    from #$table
    where
      history_id = $historyId and """ ++ afterFilter ++
        sql" order by " ++ orderBy ++ sql" limit ${limit.limit})"
    }

    for {
      rows <- updatesQuery(
        "update_history_assignments",
        filters,
        orderBy,
        limit,
        makeSubQuery,
      ) match {
        case None => Future.successful(Vector.empty[SelectFromAssignments])
        case Some(finalQuery) =>
          storage.query(
            finalQuery.toActionBuilder.as[SelectFromAssignments],
            "getAssignmentUpdates",
          ): Future[
            Vector[SelectFromAssignments]
          ]
      }
    } yield {
      rows.map { row => TreeUpdateWithMigrationId(decodeAssignment(row), row.migrationId) }
    }
  }

  private def getUnassignmentUpdates(
      filters: NonEmptyList[UpdatesFilter],
      orderBy: SQLActionBuilder,
      limit: Limit,
  )(implicit tc: TraceContext): Future[Seq[TreeUpdateWithMigrationId]] = {

    def makeSubQuery(table: String, afterFilter: SQLActionBuilderChain): SQLActionBuilderChain = {
      // after filters: updt_hist_unas_hi_mi_rt_di(_legacy), before filters: updt_hist_unas_hi_mi_di_rt(_legacy)
      sql"""
    (select
      update_id,
      record_time,
      participant_offset,
      domain_id,
      migration_id,
      reassignment_counter,
      target_domain,
      reassignment_id,
      submitter,
      contract_id
    from #$table
    where
      history_id = $historyId and """ ++ afterFilter ++
        sql" order by " ++ orderBy ++ sql" limit ${limit.limit})"
    }

    for {
      rows <- updatesQuery(
        "update_history_unassignments",
        filters,
        orderBy,
        limit,
        makeSubQuery,
      ) match {
        case None => Future.successful(Vector.empty[SelectFromUnassignments])
        case Some(finalQuery) =>
          storage.query(
            finalQuery.toActionBuilder.as[SelectFromUnassignments],
            "getUnassignmentUpdates",
          ): Future[
            Vector[SelectFromUnassignments]
          ]
      }
    } yield {
      rows.map { row => TreeUpdateWithMigrationId(decodeUnassignment(row), row.migrationId) }
    }
  }

  def getUpdatesWithoutImportUpdates(
      afterO: Option[TimestampWithMigrationId],
      limit: Limit,
  )(implicit tc: TraceContext): Future[Seq[TreeUpdateWithMigrationId]] = {
    val filters = afterFilters(afterO, includeImportUpdates = false)
    val orderBy = sql"migration_id, record_time, domain_id"
    for {
      txs <- getTxUpdates(filters, orderBy, limit)
      assignments <- getAssignmentUpdates(filters, orderBy, limit)
      unassignments <- getUnassignmentUpdates(filters, orderBy, limit)
    } yield {
      (txs ++ assignments ++ unassignments).sorted.take(limit.limit)
    }
  }

  def getLowestMigrationForRecordTime(
      recordTime: CantonTimestamp
  )(implicit tc: TraceContext): Future[Option[Long]] = {
    // Including migration >= 0 to make sure it hits the indices
    val filter = NonEmptyList.of(
      UpdatesFilter(
        sql"migration_id >= 0 and record_time > ${recordTime}",
        atOrAfter = Some(recordTime.immediateSuccessor),
      )
    )
    val orderBy = sql"migration_id, record_time, domain_id"
    val limit = HardLimit.tryCreate(1)
    for {
      txs <- getTxUpdates(filter, orderBy, limit)
      assignments <- getAssignmentUpdates(filter, orderBy, limit)
      unassignments <- getUnassignmentUpdates(filter, orderBy, limit)
    } yield {
      (txs ++ assignments ++ unassignments).sorted.headOption.map(_.migrationId)
    }
  }

  def getAllUpdates(
      afterO: Option[TimestampWithMigrationId],
      limit: PageLimit,
  )(implicit tc: TraceContext): Future[Seq[TreeUpdateWithMigrationId]] = {
    val filters = afterFilters(afterO, includeImportUpdates = true)
    // With import updates, we have to include the update id to get a deterministic order.
    // We don't have an index for this order, but this is only used in test code and deprecated scan endpoints.
    val orderBy = sql"migration_id, record_time, domain_id, update_id"
    for {
      txs <- getTxUpdates(filters, orderBy, limit)
      assignments <- getAssignmentUpdates(filters, orderBy, limit)
      unassignments <- getUnassignmentUpdates(filters, orderBy, limit)
    } yield {
      (txs ++ assignments ++ unassignments).sorted.take(limit.limit)
    }
  }

  def getUpdatesBefore(
      migrationId: Long,
      synchronizerId: SynchronizerId,
      beforeRecordTime: CantonTimestamp,
      atOrAfterRecordTime: Option[CantonTimestamp],
      limit: PageLimit,
  )(implicit tc: TraceContext): Future[Seq[TreeUpdateWithMigrationId]] = {
    val filters = beforeFilters(migrationId, synchronizerId, beforeRecordTime, atOrAfterRecordTime)
    val orderBy = sql"record_time desc"
    for {
      txs <- getTxUpdates(filters, orderBy, limit)
      assignments <- getAssignmentUpdates(filters, orderBy, limit)
      unassignments <- getUnassignmentUpdates(filters, orderBy, limit)
    } yield {
      (txs ++ assignments ++ unassignments).sorted.reverse.take(limit.limit)
    }
  }

  /** Returns paginated import updates for the given migration id.
    *
    * Note: we store original import updates in the database (as we receive them from the ledger API),
    * but we want this method to return updates that are consistent across SVs.
    * Original import updates have an update id that differs across SVs,
    * and we don't want to rely on the fact that each import update has exactly one create event.
    *
    * Therefore, we rewrite the import updates such that:
    * - Each import update has exactly one create event
    * - The update id is generated from the contract id
    *
    * Note: HttpScanHandler rewrites event ids in order to make them consistent across SVs.
    * For import updates, we need to implement the rewrite here, as it needs to implemented
    * in the database query.
    */
  def getImportUpdates(
      migrationId: Long,
      afterUpdateId: String,
      limit: PageLimit,
  )(implicit tc: TraceContext): Future[Seq[TreeUpdateWithMigrationId]] = {
    val creates =
      historyTableContainingRecordTime("update_history_creates", CantonTimestamp.MinValue)
    val transactions =
      historyTableContainingRecordTime("update_history_transactions", CantonTimestamp.MinValue)
    val query =
      // creates: updt_hist_crea_hi_mi_rt (no contract_id index), transactions: primary key on row_id
      sql"""
        select
          tx.record_time,
          tx.participant_offset,
          tx.domain_id,
          tx.migration_id,
          tx.effective_at,
          tx.workflow_id,
          tx.command_id,
          c.event_id,
          c.contract_id,
          c.created_at,
          c.template_id_package_id,
          c.template_id_module_name,
          c.template_id_entity_name,
          c.package_name,
          c.create_arguments,
          c.signatories,
          c.observers,
          c.contract_key
        from
          #$creates c,
          #$transactions tx
        where
          c.history_id = $historyId and
          c.migration_id = $migrationId and
          c.record_time = ${CantonTimestamp.MinValue} and
          c.contract_id > $afterUpdateId and
          c.update_row_id = tx.row_id
        order by c.contract_id asc
        limit ${limit.limit}
         """
    for {
      rows <- storage
        .query(
          query.toActionBuilder.as[SelectFromImportUpdates],
          "getImportUpdates",
        )
    } yield {
      rows.map { row =>
        TreeUpdateWithMigrationId(
          decodeImportTransaction(
            row
          ),
          row.migrationId,
        )
      }
    }
  }

  /** The updates, other than import updates, that created a contract of the template, with a record time in
    * `[atOrAfter, before)`, newest first.
    *
    * Reads the legacy table through its index on the template, and the partitioned table by scanning
    * the partitions that contain the record times, so keep the time window small, e.g., one day.
    */
  def getUpdatesCreating(
      template: PackageQualifiedName,
      atOrAfter: CantonTimestamp,
      before: CantonTimestamp,
      limit: PageLimit,
  )(implicit tc: TraceContext): Future[Seq[TreeUpdateWithMigrationId]] = {
    def query(creates: String) = {
      val transactions =
        if (creates.endsWith("_legacy")) "update_history_transactions_legacy"
        else "update_history_transactions"
      // creates: updt_hist_crea_hi_tidmn_tiden_pn_rid_legacy for the legacy table, no index for the partitioned one.
      // Distinct, so that the limit counts updates, not creates: callers take a page with fewer updates than the
      // limit as the end of the window.
      sql"""
        select distinct tx.update_id, c.record_time
        from #$creates c, #$transactions tx
        where c.history_id = $historyId
          and c.template_id_module_name = ${template.qualifiedName.moduleName}
          and c.template_id_entity_name = ${template.qualifiedName.entityName}
          and c.package_name = ${template.packageName}
          and c.record_time >= $atOrAfter
          and c.record_time < $before
          and c.record_time > ${CantonTimestamp.MinValue}
          and c.update_row_id = tx.row_id
          and tx.record_time = c.record_time
        order by c.record_time desc
        limit ${limit.limit}
        """
    }
    for {
      updateIds <- MonadUtil
        .sequentialTraverse(
          historyTablesToQuery("update_history_creates", Some(atOrAfter), Some(before))
        )(table =>
          storage.query(
            query(table).toActionBuilder.as[(String, CantonTimestamp)],
            "getUpdatesCreating",
          )
        )
        .map(_.flatten.distinct.sortBy { case (_, recordTime) => recordTime }.reverse)
      updates <- MonadUtil.sequentialTraverse(updateIds.take(limit.limit)) { case (updateId, _) =>
        getUpdate(updateId).map(
          _.getOrElse(
            throw new IllegalStateException(
              s"Update $updateId that created a ${template} is not in the update history"
            )
          )
        )
      }
    } yield updates
  }

  /** The import updates, rewritten like in [[getImportUpdates]], of the creates of the template,
    * of all migrations, oldest migration first. The creates of all other templates are not read.
    * There are as many as there are migrations, if the template is a singleton.
    *
    * Import updates are in the legacy table if there is one, which has an index on the template.
    */
  def getImportUpdatesCreating(
      template: PackageQualifiedName
  )(implicit tc: TraceContext): Future[Seq[TreeUpdateWithMigrationId]] = {
    val creates =
      historyTableContainingRecordTime("update_history_creates", CantonTimestamp.MinValue)
    val transactions =
      historyTableContainingRecordTime("update_history_transactions", CantonTimestamp.MinValue)
    val query =
      sql"""
        select
          tx.record_time,
          tx.participant_offset,
          tx.domain_id,
          tx.migration_id,
          tx.effective_at,
          tx.workflow_id,
          tx.command_id,
          c.event_id,
          c.contract_id,
          c.created_at,
          c.template_id_package_id,
          c.template_id_module_name,
          c.template_id_entity_name,
          c.package_name,
          c.create_arguments,
          c.signatories,
          c.observers,
          c.contract_key
        from
          #$creates c,
          #$transactions tx
        where
          c.history_id = $historyId and
          c.template_id_module_name = ${template.qualifiedName.moduleName} and
          c.template_id_entity_name = ${template.qualifiedName.entityName} and
          c.package_name = ${template.packageName} and
          c.record_time = ${CantonTimestamp.MinValue} and
          c.update_row_id = tx.row_id
        order by c.migration_id asc, c.contract_id asc
         """
    storage
      .query(query.toActionBuilder.as[SelectFromImportUpdates], "getImportUpdatesCreating")
      .map(
        _.map(row => TreeUpdateWithMigrationId(decodeImportTransaction(row), row.migrationId))
      )
  }

  def getUpdate(
      updateId: String
  )(implicit tc: TraceContext): Future[Option[TreeUpdateWithMigrationId]] = {
    val safeUpdateId = lengthLimited(updateId)
    def query(table: String) =
      // updt_hist_tran_hi_ui(_legacy)
      sql"""
      select
        row_id,
        update_id,
        record_time,
        participant_offset,
        domain_id,
        migration_id,
        effective_at,
        root_event_ids,
        workflow_id,
        command_id,
        external_transaction_hash
      from  #$table
      where update_id = $safeUpdateId
      and history_id = $historyId
        """

    for {
      rows <- MonadUtil
        .sequentialTraverse(historyTablesToQuery("update_history_transactions"))(t =>
          storage.query(query(t).toActionBuilder.as[SelectFromTransactions], "getUpdate")
        )
        .map(_.flatten)
      creates <- queryCreateEvents(rows)
      exercises <- queryExerciseEvents(rows)
    } yield {
      rows.map { row =>
        TreeUpdateWithMigrationId(
          decodeTransaction(
            row,
            creates.getOrElse(row.rowId, Seq.empty),
            exercises.getOrElse(row.rowId, Seq.empty),
          ),
          row.migrationId,
        )
      }.headOption
    }
  }

  def getUpdateByHash(
      hash: String
  )(implicit tc: TraceContext): Future[Option[TreeUpdateWithMigrationId]] = {
    val parsedExtTxnHash = HexString.parseToByteString(hash).getOrElse(ByteString.EMPTY)
    if (parsedExtTxnHash.isEmpty) {
      Future.successful(None)
    } else {
      val safeExtTxnHash = sanitizedExtTxnHash(parsedExtTxnHash)

      import storage.DbStorageConverters.setParameterOptionalByteArray
      def query(table: String) =
        // updt_hist_tran_hi_eth(_legacy), the legacy one is created at runtime and might not exist
        sql"""
      select
        row_id,
        update_id,
        record_time,
        participant_offset,
        domain_id,
        migration_id,
        effective_at,
        root_event_ids,
        workflow_id,
        command_id,
        external_transaction_hash
      from  #$table
      where external_transaction_hash = $safeExtTxnHash
      and history_id = $historyId
        """

      for {
        rows <- MonadUtil
          .sequentialTraverse(historyTablesToQuery("update_history_transactions"))(t =>
            storage
              .query(query(t).toActionBuilder.as[SelectFromTransactions], "getUpdateByHash")
          )
          .map(_.flatten)
        creates <- queryCreateEvents(rows)
        exercises <- queryExerciseEvents(rows)
      } yield {
        rows.map { row =>
          TreeUpdateWithMigrationId(
            decodeTransaction(
              row,
              creates.getOrElse(row.rowId, Seq.empty),
              exercises.getOrElse(row.rowId, Seq.empty),
            ),
            row.migrationId,
          )
        }.headOption
      }
    }
  }

  private def queryCreateEvents(
      transactions: Seq[SelectFromTransactions]
  )(implicit tc: TraceContext): Future[Map[Long, Seq[SelectFromCreateEvents]]] =
    MonadUtil
      .sequentialTraverse(
        transactions
          .groupBy1(tx => historyTableContainingRecordTime("update_history_creates", tx.recordTime))
          .toSeq
      ) { case (table, txs) =>
        val recordTimes = txs.map(_.recordTime)
        storage.query(
          // updt_hist_crea_unique_legacy / updt_hist_crea_uri
          (sql"""
        select
          update_row_id,
          event_id,
          contract_id,
          created_at,
          template_id_package_id,
          template_id_module_name,
          template_id_entity_name,
          package_name,
          create_arguments,
          signatories,
          observers,
          contract_key,
          record_time
        from #$table
        where """ ++ DbStorage.toInClause("update_row_id", txs.map(_.rowId)) ++
            sql" and record_time between ${recordTimes.min1} and ${recordTimes.max1}").toActionBuilder
            .as[SelectFromCreateEvents],
          "queryCreateEvents",
        )
      }
      .map(_.flatten.groupBy(_.updateRowId))

  private def queryExerciseEvents(
      transactions: Seq[SelectFromTransactions]
  )(implicit tc: TraceContext): Future[Map[Long, Seq[SelectFromExerciseEvents]]] =
    MonadUtil
      .sequentialTraverse(
        transactions
          .groupBy1(tx =>
            historyTableContainingRecordTime("update_history_exercises", tx.recordTime)
          )
          .toSeq
      ) { case (table, txs) =>
        val recordTimes = txs.map(_.recordTime)
        storage.query(
          // updt_hist_exer_unique_legacy / updt_hist_exer_uri
          (sql"""
        select
          update_row_id,
          event_id,
          child_event_ids,
          choice,
          template_id_package_id,
          template_id_module_name,
          template_id_entity_name,
          contract_id,
          consuming,
          package_name,
          argument,
          result,
          acting_parties,
          interface_id_package_id,
          interface_id_module_name,
          interface_id_entity_name
        from #$table
        where """ ++ DbStorage.toInClause("update_row_id", txs.map(_.rowId)) ++
            sql" and record_time between ${recordTimes.min1} and ${recordTimes.max1}").toActionBuilder
            .as[SelectFromExerciseEvents],
          "queryExerciseEvents",
        )
      }
      .map(_.flatten.groupBy(_.updateRowId))

  /** Decodes the result of fetching one import contract ([[SelectFromImportUpdates]]) into
    * an artificial update ([[UpdateHistoryResponse]]) with exactly one create event.
    *
    * The result of this method should be consistent and stable. Values of fields that could
    * differ across SVs or across Canton versions are rewritten using determinisitic values.
    *
    * The deterministic values chosen here will be persisted in the UpdateHistory database
    * of late-joining SVs when they backfill import updates.
    * If you change any of the deterministic values here, it will lead to BFT consistency
    * warnings until all SV nodes have deployed the new version.
    */
  private def decodeImportTransaction(
      updateRow: SelectFromImportUpdates
  ): UpdateHistoryResponse = {
    // We don't use any prefix so that we can use an index on contract ids when fetching import updates.
    val updateId = updateRow.contractId
    val eventNodeId = 0
    // The prefix needs to be preserved, because we're relying on it to determine whether a given update
    // was an import update.
    val workflowId = s"${IMPORT_ACS_WORKFLOW_ID_PREFIX}-${updateId}"
    // Command id and participant offset are not included in API responses,
    // but we're making them consistent anyway.
    val commandId = ""
    val offset = 0L

    val createEvent = new CreatedEvent(
      /*witnessParties = */ java.util.Collections.emptyList(),
      /*offset = */ 0, // not populated
      /*nodeId = */ eventNodeId,
      /*templateId = */ tid(
        updateRow.templatePackageId,
        updateRow.templateModuleName,
        updateRow.templateEntityName,
      ),
      /* packageName = */ updateRow.packageName,
      /*contractId = */ updateRow.contractId,
      /*arguments = */ ProtobufCodec.deserializeValue(updateRow.createArguments).asRecord().get(),
      /*createdEventBlob = */ ByteString.EMPTY,
      /*interfaceViews = */ java.util.Collections.emptyMap(),
      /*failedInterfaceViews = */ java.util.Collections.emptyMap(),
      /*contractKey = */ updateRow.contractKey.map(ProtobufCodec.deserializeValue).toJava,
      /*signatories = */ updateRow.signatories.getOrElse(missingStringSeq).asJava,
      /*observers = */ updateRow.observers.getOrElse(missingStringSeq).asJava,
      /*createdAt = */ updateRow.createdAt.toInstant,
      /*acsDelta = */ false,
      /*representativePackageId = */ updateRow.templatePackageId,
    )

    UpdateHistoryResponse(
      update = TransactionTreeUpdate(
        new Transaction(
          /*updateId = */ updateId,
          /*commandId = */ commandId,
          /*workflowId = */ workflowId,
          /*effectiveAt = */ updateRow.effectiveAt.toInstant,
          /*events = */ java.util.Collections.singletonList(createEvent),
          /*offset = */ offset,
          /*synchronizerId = */ updateRow.synchronizerId,
          /*traceContext = */ TraceContextOuterClass.TraceContext.getDefaultInstance,
          /*recordTime = */ updateRow.recordTime.toInstant,
          // Import updates are not externally signed, so the transaction has no hash.
          /*externalTransactionHash = */ ByteString.EMPTY,
          /*paidTrafficCost = */ 0L,
        )
      ),
      synchronizerId = SynchronizerId.tryFromString(updateRow.synchronizerId),
    )
  }

  private def decodeTransaction(
      updateRow: SelectFromTransactions,
      createRows: Seq[SelectFromCreateEvents],
      exerciseRows: Seq[SelectFromExerciseEvents],
  ): UpdateHistoryResponse = {

    val createEvents = createRows.map(_.toCreatedEvent.event)
    // TODO(#640) - remove this conversion as it's costly
    val nodesWithChildren = exerciseRows
      .map(exercise =>
        EventId.nodeIdFromEventId(exercise.eventId) -> exercise.childEventIds
          .map(EventId.nodeIdFromEventId)
      )
      .toMap
    val lastDescendantNodes = EventId.lastDescendantNodesFromChildNodeIds(
      exerciseRows.map(r => EventId.nodeIdFromEventId(r.eventId)),
      nodesWithChildren,
    )
    val exerciseEvents = exerciseRows.map { row =>
      val nodeId = EventId.nodeIdFromEventId(row.eventId)
      new ExercisedEvent(
        /*witnessParties = */ java.util.Collections.emptyList(),
        /*offset = */ 0, // not populated
        /*nodeId = */ nodeId,
        /*templateId = */ tid(
          row.templatePackageId,
          row.templateModuleName,
          row.templateEntityName,
        ),
        /*packageName = */ row.packageName.getOrElse(missingString),
        /*interfaceId = */ tid(
          row.interfacePackageId,
          row.interfaceModuleName,
          row.interfaceEntityName,
        ).toJava,
        /*contractId = */ row.contractId,
        /*choice = */ row.choice,
        /*choiceArgument = */ ProtobufCodec.deserializeValue(row.argument),
        /*actingParties = */ row.actingParties.getOrElse(missingStringSeq).asJava,
        /*consuming = */ row.consuming,
        /*lastDescendedNodeId = */ Integer.valueOf(
          lastDescendantNodes.getOrElse(
            nodeId,
            throw new IllegalStateException(s"Node $nodeId was not in lastDescendantNodes"),
          )
        ),
        /*exerciseResult = */ ProtobufCodec.deserializeValue(row.result),
        /*implementedInterfaces = */ java.util.Collections.emptyList(),
        /*acsDelta = */ false,
      )
    }
    val events: Seq[Event] = (createEvents ++ exerciseEvents).toVector.sortBy(_.getNodeId)

    UpdateHistoryResponse(
      update = TransactionTreeUpdate(
        new Transaction(
          /*updateId = */ updateRow.updateId,
          /*commandId = */ updateRow.commandId.getOrElse(missingString),
          /*workflowId = */ updateRow.workflowId.getOrElse(missingString),
          /*effectiveAt = */ updateRow.effectiveAt.toInstant,
          /*events = */ events.asJava,
          /*offset = */ LegacyOffset.Api.assertFromStringToLong(updateRow.participantOffset),
          /*synchronizerId = */ updateRow.synchronizerId,
          /*traceContext = */ TraceContextOuterClass.TraceContext.getDefaultInstance,
          /*recordTime = */ updateRow.recordTime.toInstant,
          /*externalTransactionHash = */ ByteString.copyFrom(updateRow.externalTransactionHash),
          /*paidTrafficCost = */ 0L,
        )
      ),
      synchronizerId = SynchronizerId.tryFromString(updateRow.synchronizerId),
    )
  }

  private def decodeAssignment(
      row: SelectFromAssignments
  ): UpdateHistoryResponse = {
    UpdateHistoryResponse(
      ReassignmentUpdate(
        Reassignment[Assign](
          updateId = row.updateId,
          offset = row.participantOffset,
          recordTime = row.recordTime,
          event = Assign(
            submitter = row.submitter,
            source = row.sourceDomain,
            target = row.synchronizerId,
            unassignId = row.reassignmentId,
            createdEvent = new CreatedEvent(
              /*witnessParties = */ java.util.Collections.emptyList(),
              /*offset = */ 0, // not populated
              /*nodeId = */ EventId.nodeIdFromEventId(row.eventId),
              /*templateId = */ tid(
                row.templatePackageId,
                row.templateModuleName,
                row.templateEntityName,
              ),
              /*packageName = */ row.packageName,
              /*contractId = */ row.contractId,
              /*arguments = */ ProtobufCodec.deserializeValue(row.createArguments).asRecord().get(),
              /*createdEventBlob = */ ByteString.EMPTY,
              /*interfaceViews = */ java.util.Collections.emptyMap(),
              /*failedInterfaceViews = */ java.util.Collections.emptyMap(),
              /*contractKey = */ java.util.Optional.empty(),
              /*signatories = */ row.signatories.getOrElse(missingStringSeq).asJava,
              /*observers = */ row.observers.getOrElse(missingStringSeq).asJava,
              /*createdAt = */ row.createdAt.toInstant,
              /*acsDelta = */ false,
              /*representativePackageId = */ row.templatePackageId,
            ),
            counter = row.reassignmentCounter,
          ),
        )
      ),
      row.synchronizerId,
    )
  }

  private def decodeUnassignment(
      row: SelectFromUnassignments
  ): UpdateHistoryResponse = {
    UpdateHistoryResponse(
      ReassignmentUpdate(
        Reassignment[Unassign](
          updateId = row.updateId,
          offset = row.participantOffset,
          recordTime = row.recordTime,
          event = Unassign(
            submitter = row.submitter,
            source = row.synchronizerId,
            target = row.targetDomain,
            unassignId = row.reassignmentId,
            counter = row.reassignmentCounter,
            contractId = new ContractId(row.contractId),
          ),
        )
      ),
      row.synchronizerId,
    )
  }

  private implicit lazy val GetResultSelectFromTransactions: GetResult[SelectFromTransactions] =
    GetResult { prs =>
      import prs.*
      def nextNonNullByteArray = prs.nextBytesOption().getOrElse(Array.emptyByteArray)
      (SelectFromTransactions.apply _).tupled(
        (
          <<[Long],
          <<[String],
          <<[CantonTimestamp],
          <<[String],
          <<[String],
          <<[Long],
          <<[CantonTimestamp],
          <<[Seq[String]],
          <<[Option[String]],
          <<[Option[String]],
          /* <<[Array[Byte]], */ nextNonNullByteArray,
        )
      )
    }

  private implicit lazy val GetResultSelectFromExerciseEvents: GetResult[SelectFromExerciseEvents] =
    GetResult { prs =>
      import prs.*
      (SelectFromExerciseEvents.apply _).tupled(
        (
          <<[Long],
          <<[String],
          <<[Seq[String]],
          <<[String],
          <<[String],
          <<[String],
          <<[String],
          <<[String],
          <<[Boolean],
          <<[Option[String]],
          <<[String],
          <<[String],
          <<[Option[Seq[String]]],
          <<[Option[String]],
          <<[Option[String]],
          <<[Option[String]],
        )
      )
    }

  private implicit lazy val GetResultSelectFromAssignments: GetResult[SelectFromAssignments] =
    GetResult { prs =>
      import prs.*
      (SelectFromAssignments.apply _).tupled(
        (
          <<[String],
          <<[CantonTimestamp],
          LegacyOffset.Api.assertFromStringToLong(<<[String]),
          <<[SynchronizerId],
          <<[Long],
          <<[Long],
          <<[SynchronizerId],
          <<[String],
          <<[PartyId],
          <<[String],
          <<[String],
          <<[CantonTimestamp],
          <<[String],
          <<[String],
          <<[String],
          <<[String],
          <<[String],
          <<[Option[Seq[String]]],
          <<[Option[Seq[String]]],
          <<[Option[String]],
        )
      )
    }

  private implicit lazy val GetResultSelectFromUnassignments: GetResult[SelectFromUnassignments] =
    GetResult { prs =>
      import prs.*
      (SelectFromUnassignments.apply _).tupled(
        (
          <<[String],
          <<[CantonTimestamp],
          LegacyOffset.Api.assertFromStringToLong(<<[String]),
          <<[SynchronizerId],
          <<[Long],
          <<[Long],
          <<[SynchronizerId],
          <<[String],
          <<[PartyId],
          <<[String],
        )
      )
    }

  private implicit lazy val GetResultSelectFromImportUpdates: GetResult[SelectFromImportUpdates] =
    GetResult { prs =>
      import prs.*
      (SelectFromImportUpdates.apply _).tupled(
        (
          <<[CantonTimestamp],
          <<[String],
          <<[String],
          <<[Long],
          <<[CantonTimestamp],
          <<[Option[String]],
          <<[Option[String]],
          <<[String],
          <<[String],
          <<[CantonTimestamp],
          <<[String],
          <<[String],
          <<[String],
          <<[String],
          <<[String],
          <<[Option[Seq[String]]],
          <<[Option[Seq[String]]],
          <<[Option[String]],
        )
      )
    }

  /** Returns the record time range of sequenced events excluding ACS imports after a HDM.
    * Only reads the partitioned tables, not the legacy ones: this is only used by backfilling, which will go away.
    */
  def getRecordTimeRangeBySynchronizer(
      migrationId: Long
  )(implicit tc: TraceContext): Future[Map[SynchronizerId, DomainRecordTimeRange]] = {
    // This query is rather tricky, there are two parts we need to tackle:
    // 1. get the list of distinct domain ids
    // 2. for each of them get the min and max record time
    // A naive group by does not hit an index for either of them.
    // To get the list of domain ids we simulate a loose index scan as describe in https://wiki.postgresql.org/wiki/Loose_indexscan.
    // We then exploit a lateral join to get the record time range as described in https://www.timescale.com/blog/select-the-most-recent-record-of-many-items-with-postgresql/.
    // This relies on the number of domain ids being reasonably small to perform well which is a valid assumption.
    def range(table: String): Future[Map[SynchronizerId, DomainRecordTimeRange]] = {
      storage
        .query(
          // loose index scan over updt_hist_*_hi_mi_di_rt
          sql"""
            with recursive domains AS (
              select min(domain_id) AS domain_id FROM #$table where history_id = $historyId and migration_id = $migrationId
              union ALL
              select (select min(domain_id) FROM #$table WHERE history_id = $historyId and migration_id = $migrationId and domain_id > domains.domain_id)
              FROM domains where domain_id is not null
            )
            select domain_id, min_record_time, max_record_time
            from domains
            inner join lateral (select min(record_time) as min_record_time, max(record_time) as max_record_time from #$table where history_id = $historyId and migration_id = $migrationId and domain_id = domains.domain_id and record_time > ${CantonTimestamp.MinValue}) time_range
            on true
            where domain_id is not null
           """
            .as[(SynchronizerId, Option[CantonTimestamp], Option[CantonTimestamp])],
          s"getRecordTimeRange.$table",
        )
        .map(row =>
          row.view
            .flatMap(row =>
              for {
                min <- row._2
                max <- row._3
              } yield row._1 -> DomainRecordTimeRange(min, max)
            )
            .toMap
        )
    }

    MonadUtil
      .sequentialTraverse(updateTables)(range)
      .map(_.foldMap(identity))
  }

  /** Returns the record time range of sequenced events excluding ACS imports after a HDM,
    * or None if there are no sequenced events for the given migration id.
    */
  def getRecordTimeRange(
      migrationId: Long
  )(implicit tc: TraceContext): Future[Option[DomainRecordTimeRange]] = {

    def rangeForTable(table: String): SQLActionBuilder = {
      // updt_hist_*_hi_mi_rt_di(_legacy)
      sql"""
        select min(record_time) as min_record_time, max(record_time) as max_record_time
        from #$table
        where history_id = $historyId
        and migration_id = $migrationId
        and record_time > ${CantonTimestamp.MinValue}
      """
    }
    val tables = updateTables.forgetNE.flatMap(historyTablesToQuery(_))
    NonEmpty.from(tables.map(t => sql"(" ++ rangeForTable(t) ++ sql")")) match {
      case None => Future.successful(None)
      case Some(ranges) =>
        storage
          .query(
            (sql"""
              select min(min_record_time) as min_record_time, max(max_record_time) as max_record_time
              from (""" ++ unionAll(ranges) ++ sql""") all_ranges
            """).toActionBuilder
              .as[(Option[CantonTimestamp], Option[CantonTimestamp])]
              .head
              .map(row =>
                for {
                  min <- row._1
                  max <- row._2
                } yield DomainRecordTimeRange(min, max)
              ),
            s"getRecordTimeRange",
          )
    }
  }

  def getLastImportUpdateId(
      migrationId: Long
  )(implicit tc: TraceContext): Future[Option[String]] = {
    if (enableImportUpdateBackfill) {
      val creates =
        historyTableContainingRecordTime("update_history_creates", CantonTimestamp.MinValue)
      storage.query(
        // updt_hist_crea_hi_mi_rt
        sql"""
        select
          -- Note: to make update ids consistent across SVs, we use the contract id as the update id.
          max(c.contract_id)
        from
          #$creates c
        where
          history_id = $historyId and
          migration_id = $migrationId and
          record_time = ${CantonTimestamp.MinValue}
      """.as[Option[String]].head,
        s"getLastImportUpdateId",
      )
    } else {
      Future.successful(None)
    }
  }

  // Only reads the partitioned tables, not the legacy ones: this is only used by backfilling, which will go away.
  def getPreviousMigrationId(migrationId: Long)(implicit
      tc: TraceContext
  ): Future[Option[Long]] = {
    def previousId(table: String) = {
      storage.query(
        // The following is equivalent to:
        //     select max(migration_id)
        //     from #$table
        //     where history_id = $historyId and migration_id < $migrationId
        // but uses a recursive CTE to avoid a backwards-index-scan which attempts to read most of the table.
        // loose index scan over updt_hist_*_hi_mi_rt_di
        sql"""
          WITH RECURSIVE t AS (
             (SELECT migration_id FROM #$table where history_id = $historyId and migration_id < $migrationId ORDER BY migration_id LIMIT 1)
             UNION ALL
             SELECT (SELECT migration_id FROM #$table WHERE history_id = $historyId and migration_id < $migrationId and migration_id > t.migration_id ORDER BY migration_id LIMIT 1)
             FROM t
             WHERE t.migration_id IS NOT NULL
             )
          SELECT MAX(migration_id) FROM t WHERE migration_id IS NOT NULL;
           """.as[Option[Long]].head,
        s"getPreviousMigrationId.$table",
      )
    }

    MonadUtil
      .sequentialTraverse(updateTables)(previousId)
      .map(_.flatten.maxOption)
  }

  private[this] def getFirstMigrationId(historyId: Long)(implicit
      tc: TraceContext
  ): Future[Option[Long]] = {
    def previousId(table: String) = {
      storage.query(
        // updt_hist_*_hi_mi_rt_di(_legacy)
        sql"""
             select min(migration_id)
             from #$table
             where history_id = $historyId
           """.as[Option[Long]].head,
        s"getFirstMigrationId.$table",
      )
    }

    MonadUtil
      .sequentialTraverse(updateTables.forgetNE.flatMap(historyTablesToQuery(_)))(previousId)
      .map(_.flatten.minOption)
  }

  /** Returns the migration id at which the import update backfilling should start.
    * Only reads the partitioned tables, not the legacy ones: this is only used by backfilling, which will go away.
    */
  private[this] def getImportUpdateBackfillingMigrationId()(implicit
      tc: TraceContext
  ): Future[Option[Long]] = {
    for {
      importUpdateBackfillingComplete <- storage
        .query(
          // update_history_backfilling_pkey
          sql"""
          select import_updates_complete
          from update_history_backfilling
          where history_id = $historyId
        """.as[Boolean].head,
          "getImportUpdateBackfillingMigrationId.1",
        )
      (firstMigration, lastMigration) <- storage.query(
        // updt_hist_tran_hi_mi_rt_di
        sql"""
             select min(migration_id), max(migration_id)
             from update_history_transactions
             where history_id = $historyId
           """.as[(Option[Long], Option[Long])].head,
        s"getImportUpdateBackfillingMigrationId.2",
      )
      firstMigrationWithImportUpdates <- storage.query(
        // updt_hist_tran_hi_mi_rt_di
        sql"""
             select min(migration_id)
             from update_history_transactions
             where history_id = $historyId
              and record_time = ${CantonTimestamp.MinValue}
           """.as[Option[Long]].head,
        s"getImportUpdateBackfillingMigrationId.3",
      )
    } yield {
      if (importUpdateBackfillingComplete) {
        // Import updates backfilling complete, we know everything about import updates up to the very first migration.
        firstMigration
      } else {
        // Import updates backfilling not complete yet, return the first migration that has any import updates,
        // or, if there are no import updates whatsoever, the last migration.
        if (firstMigrationWithImportUpdates.isDefined) {
          firstMigrationWithImportUpdates
        } else {
          lastMigration
        }
      }
    }
  }

  def getBackfillingState()(implicit
      tc: TraceContext
  ): Future[BackfillingState] =
    getBackfillingStateForHistory(historyId)

  private[this] def getBackfillingStateForHistory(historyId: Long)(implicit
      tc: TraceContext
  ): Future[BackfillingState] = {
    backfillingRequired match {
      case BackfillingRequirement.BackfillingNotRequired =>
        Future.successful(BackfillingState.Complete)
      case BackfillingRequirement.NeedsBackfilling =>
        storage
          .query(
            // update_history_backfilling_pkey
            sql"""
          select complete, import_updates_complete
          from update_history_backfilling
          where history_id = $historyId
        """.as[(Boolean, Boolean)].headOption,
            "getBackfillingStateForHistory",
          )
          .map {
            case Some((updatesComplete, importUpdatesComplete)) =>
              if (updatesComplete && importUpdatesComplete) {
                BackfillingState.Complete
              } else if (
                updatesComplete && (!enableImportUpdateBackfill || lastLegacyRecordTime.isDefined)
              ) {
                // If import update backfilling is disabled, behave as if it was not implemented.
                // Update history from before the cutover to partitioned tables turns it off;
                // the import updates this history holds are still served to peers.
                BackfillingState.Complete
              } else {
                BackfillingState.InProgress(
                  updatesComplete = updatesComplete,
                  importUpdatesComplete = importUpdatesComplete,
                )
              }
            case None => BackfillingState.NotInitialized
          }
    }
  }

  private[this] def setBackfillingComplete()(implicit
      tc: TraceContext
  ): Future[Unit] = {
    assert(backfillingRequired == BackfillingRequirement.NeedsBackfilling)
    storage
      .update(
        // update_history_backfilling_pkey
        sqlu"""
          update update_history_backfilling
          set complete = true
          where history_id = $historyId
        """,
        "setBackfillingComplete",
      )
      .map(_ => ())
  }

  private[this] def setBackfillingImportUpdatesComplete()(implicit
      tc: TraceContext
  ): Future[Unit] =
    storage
      .update(
        // update_history_backfilling_pkey
        sqlu"""
          update update_history_backfilling
          set import_updates_complete = true
          where history_id = $historyId
        """,
        "setBackfillingImportUpdatesComplete",
      )
      .map(_ => ())

  def initializeBackfilling(
      joiningMigrationId: Long,
      joiningSynchronizerId: SynchronizerId,
      joiningUpdateId: String,
      complete: Boolean,
  )(implicit
      tc: TraceContext
  ): Future[Unit] = {
    assert(backfillingRequired == BackfillingRequirement.NeedsBackfilling)
    logger.info(
      s"Initializing backfilling for history $historyId with joiningMigrationId=$joiningMigrationId, joiningSynchronizerId=$joiningSynchronizerId, joiningUpdateId=$joiningUpdateId, and complete=$complete"
    )
    val safeUpdateId = lengthLimited(joiningUpdateId)
    storage
      .update(
        // update_history_backfilling_pkey
        sqlu"""
          insert into update_history_backfilling (history_id, joining_migration_id, joining_domain_id, joining_update_id, complete, import_updates_complete)
          values ($historyId, $joiningMigrationId, $joiningSynchronizerId, $safeUpdateId, $complete, $complete)
          on conflict (history_id) do update set
            joining_migration_id = $joiningMigrationId,
            joining_domain_id = $joiningSynchronizerId,
            joining_update_id = $safeUpdateId,
            complete = $complete,
            import_updates_complete = $complete
        """,
        "initializeBackfilling",
      )
      .map(_ => ())
  }

  private def readOffsetAction(): DBIOAction[Option[Long], NoStream, Effect.Read] =
    // update_history_last_ingested_offsets_pkey
    sql"""
        select last_ingested_offset
        from update_history_last_ingested_offsets
        where history_id = $historyId and migration_id = $domainMigrationId
      """
      .as[Option[String]]
      .head
      .map(_.map(LegacyOffset.Api.assertFromStringToLong))

  /** Testing API: lookup last ingested offset */
  private[store] def lookupLastIngestedOffset()(implicit tc: TraceContext): Future[Option[Long]] = {
    storage.query(readOffsetAction(), "readOffset")
  }

  /** @return True if the passed migration id was fully backfilled.
    *         This applies to the current migration id, where it either didn't need to backfill,
    *         or backfilled because it joined late.
    *         And also for past migrations, whether the SV was present in them or not.
    */
  def isHistoryBackfilled(migrationId: Long)(implicit tc: TraceContext) = {
    sourceHistory.migrationInfo(migrationId) map (_.exists { i =>
      i.complete && i.importUpdatesComplete
    })
  }

  lazy val sourceHistory: HistoryBackfilling.SourceHistory[UpdateHistoryResponse] =
    new HistoryBackfilling.SourceHistory[UpdateHistoryResponse] {
      override def isReady: Boolean = state.get().initialized.isCompleted
      override def migrationInfo(
          migrationId: Long
      )(implicit tc: TraceContext): Future[Option[SourceMigrationInfo]] = for {
        // Note: As the following queries are not wrapped in a REPEATABLE_READ transaction,
        // the individual results do not form a consistent snapshot of the migration metadata.
        // This is fine because update history is append-only,
        // but we have to make sure to query the state first to avoid returning record time ranges
        // from before the update history was initialized.
        state <- getBackfillingState()
        previousMigrationId <- getPreviousMigrationId(migrationId)
        recordTimeRange <- getRecordTimeRangeBySynchronizer(migrationId)
        lastImportUpdateId <- getLastImportUpdateId(migrationId)
      } yield {
        state match {
          case BackfillingState.NotInitialized =>
            None
          case BackfillingState.Complete =>
            Option.when(recordTimeRange.nonEmpty)(
              SourceMigrationInfo(
                previousMigrationId = previousMigrationId,
                recordTimeRange = recordTimeRange,
                lastImportUpdateId = lastImportUpdateId,
                complete = true,
                importUpdatesComplete = true,
              )
            )
          case BackfillingState.InProgress(updatesComplete, importUpdatesComplete) =>
            Option.when(recordTimeRange.nonEmpty)(
              SourceMigrationInfo(
                previousMigrationId = previousMigrationId,
                recordTimeRange = recordTimeRange,
                lastImportUpdateId = lastImportUpdateId,
                // Note: this will only report this migration as "complete" if the backfilling process has completed for
                // all migration ids (`state` contains global information, across all migrations).
                // This is not wrong, but we could also report this migration as complete if there exists any data on
                // the previous migration.
                complete = updatesComplete,
                importUpdatesComplete = importUpdatesComplete,
              )
            )
        }
      }

      override def items(
          migrationId: Long,
          synchronizerId: SynchronizerId,
          before: CantonTimestamp,
          count: Int,
      )(implicit tc: TraceContext): Future[Seq[UpdateHistoryResponse]] = {
        getUpdatesBefore(
          migrationId = migrationId,
          synchronizerId = synchronizerId,
          beforeRecordTime = before,
          atOrAfterRecordTime = None,
          limit = PageLimit.tryCreate(count),
        ).map(_.map(_.update))
      }
    }

  class DestinationHistoryImplementation
      extends HistoryBackfilling.DestinationHistory[UpdateHistoryResponse]
      with ImportUpdatesBackfilling.DestinationImportUpdates[UpdateHistoryResponse] {

    override def isReady = state.get().initialized.isCompleted

    override def backfillingInfo(implicit
        tc: TraceContext
    ): Future[Option[DestinationBackfillingInfo]] = (for {
      state <- OptionT.liftF(getBackfillingState())
      if state != BackfillingState.NotInitialized
      migrationId <- OptionT(getFirstMigrationId(historyId))
      recordTimeRange <- OptionT.liftF(getRecordTimeRangeBySynchronizer(migrationId))
    } yield DestinationBackfillingInfo(
      migrationId = migrationId,
      backfilledAt = recordTimeRange.view.mapValues(_.min).toMap,
    )).value

    override def importUpdatesBackfillingInfo(implicit
        tc: TraceContext
    ): Future[Option[DestinationImportUpdatesBackfillingInfo]] = (for {
      state <- OptionT.liftF(getBackfillingState())
      if state != BackfillingState.NotInitialized
      migrationId <- OptionT(getImportUpdateBackfillingMigrationId())
      lastUpdateId <- OptionT.liftF(getLastImportUpdateId(migrationId))
    } yield DestinationImportUpdatesBackfillingInfo(
      migrationId = migrationId,
      lastUpdateId = lastUpdateId,
    )).value

    override def insert(
        migrationId: Long,
        synchronizerId: SynchronizerId,
        items: Seq[UpdateHistoryResponse],
    )(implicit
        tc: TraceContext
    ): Future[DestinationHistory.InsertResult] = {
      insertItems(migrationId, items).map { insertedItems =>
        val ingestedEvents = IngestedEvents.eventCount(insertedItems.map(_.update).collect {
          case TransactionTreeUpdate(tree) => tree
        })
        DestinationHistory.InsertResult(
          backfilledUpdates = insertedItems.size.toLong,
          backfilledExercisedEvents = ingestedEvents.numExercisedEvents,
          backfilledCreatedEvents = ingestedEvents.numCreatedEvents,
          lastBackfilledRecordTime = insertedItems.last.update.recordTime,
        )
      }
    }

    override def insertImportUpdates(
        migrationId: Long,
        items: Seq[UpdateHistoryResponse],
    )(implicit
        tc: TraceContext
    ): Future[DestinationImportUpdates.InsertResult] = {
      insertItems(migrationId, items).map(insertedItems =>
        DestinationImportUpdates.InsertResult(
          migrationId = migrationId,
          backfilledContracts = insertedItems.size.toLong,
        )
      )
    }

    private def insertItems(
        migrationId: Long,
        items: Seq[UpdateHistoryResponse],
    )(implicit
        tc: TraceContext
    ): Future[NonEmptyList[UpdateHistoryResponse]] = {
      assert(backfillingRequired == BackfillingRequirement.NeedsBackfilling)
      val nonEmpty = NonEmptyList
        .fromFoldable(items)
        .getOrElse(
          throw new RuntimeException("insert() must not be called with an empty sequence")
        )
      // Because DbStorage requires all actions to be idempotent, and we can't just slap a "ON CONFLICT DO NOTHING"
      // onto all subqueries of ingestUpdate_() because they are using "RETURNING" which doesn't work with the above,
      // we simply check whether one of the items was already inserted.
      val (headItemTable, headItemRecordTime, headItemSynchronizerId, headItemUpdateId) =
        nonEmpty.head.update match {
          case TransactionTreeUpdate(tree) =>
            (
              "update_history_transactions",
              CantonTimestamp.assertFromInstant(tree.getRecordTime),
              SynchronizerId.tryFromString(tree.getSynchronizerId),
              tree.getUpdateId,
            )
          case ReassignmentUpdate(update) =>
            update.event match {
              case _: ReassignmentEvent.Assign =>
                (
                  "update_history_assignments",
                  update.recordTime,
                  update.event.target,
                  update.updateId,
                )
              case _: ReassignmentEvent.Unassign =>
                (
                  "update_history_unassignments",
                  update.recordTime,
                  update.event.source,
                  update.updateId,
                )
            }
        }

      val action = for {
        itemExists <-
          // Only reads the partitioned tables, not the legacy ones: this is only used by backfilling, which will go away.
          // updt_hist_*_hi_mi_ui_u
          sql"""
             select exists(
               select row_id
               from #$headItemTable
               where
                 history_id = $historyId and
                 migration_id = $migrationId and
                 domain_id = $headItemSynchronizerId and
                 record_time = $headItemRecordTime and
                 update_id = $headItemUpdateId
             )
           """.as[Boolean].head
        _ <-
          if (!itemExists) {
            DBIOAction
              .sequence(items.map { item =>
                ingestUpdate_(item.update, migrationId)
              })
          } else {
            DBIOAction.successful(())
          }
      } yield nonEmpty

      storage
        .queryAndUpdate(
          action.transactionally,
          "destinationHistory.insert",
        )
        .map { nonEmpty =>
          nonEmpty
        }
    }

    override def markBackfillingComplete()(implicit
        tc: TraceContext
    ): Future[Unit] = setBackfillingComplete()

    override def markImportUpdatesBackfillingComplete()(implicit tc: TraceContext): Future[Unit] =
      setBackfillingImportUpdatesComplete()
  }

  /** The record time and migration of the earliest update stored after
    * `after`, in any migration up to the current one. Record times grow from
    * one migration to the next, so that is the earliest stored update of the
    * first migration that has one.
    */
  def getEarliestUpdateAfter(after: CantonTimestamp)(implicit
      tc: TraceContext
  ): Future[Option[TimestampWithMigrationId]] = {
    def earliestInMigration(migrationId: Long): Future[Option[TimestampWithMigrationId]] = {
      def minForTable(table: String): SQLActionBuilder =
        sql"""
          select min(record_time) as min_record_time
          from #$table
          where history_id = $historyId
          and migration_id = $migrationId
          and record_time > $after
        """
      // The min of the per-table mins. Per table, an index-only scan of
      // updt_hist_*_hi_mi_rt_di with LIMIT 1: a few pages, also when nothing
      // matches. No table scan.
      storage
        .query(
          (sql"select min(min_record_time) from (" ++ unionAllUpdateTables(minForTable) ++
            sql") all_mins").toActionBuilder.as[Option[CantonTimestamp]].head,
          "getEarliestUpdateAfter",
        )
        .map(_.map(TimestampWithMigrationId(_, migrationId)))
    }
    // One query per migration, as long as none has an update after `after`;
    // there are only a few migrations.
    (0L to domainMigrationId).foldLeft(Future.successful(Option.empty[TimestampWithMigrationId])) {
      (earlier, migrationId) =>
        earlier.flatMap {
          case found @ Some(_) => Future.successful(found)
          case None => earliestInMigration(migrationId)
        }
    }
  }

  /** Which of `updateIds` are stored in the given migration with a record time
    * between `fromRecordTime` and `toRecordTime` (inclusive).
    */
  def getStoredUpdateIds(
      migrationId: Long,
      fromRecordTime: CantonTimestamp,
      toRecordTime: CantonTimestamp,
      updateIds: NonEmpty[Seq[String]],
  )(implicit tc: TraceContext): Future[Set[String]] = {
    def storedInTable(table: String): SQLActionBuilder =
      sql"""
        select update_id
        from #$table
        where history_id = $historyId
        and migration_id = $migrationId
        and record_time >= $fromRecordTime
        and record_time <= $toRecordTime
        and update_id = any(${updateIds.toArray[String]})
      """
    // Per table, Postgres either scans updt_hist_*_hi_mi_rt_di over the
    // record time range and filters on update_id, or looks up each id in
    // an index on update_id, whichever it estimates cheaper. Never a table
    // scan: the cost is bounded by the number of ids or by the rows in the
    // range, which callers keep to one batch.
    storage
      .query(
        unionAllUpdateTables(storedInTable).as[String],
        "getStoredUpdateIds",
      )
      .map(_.toSet)
  }

  /** Creates the update history partitions covering record times from
    * `fromRecordTime` to `toRecordTime`, for writers that insert before the
    * record times of live ingestion.
    */
  def ensurePartitionsFor(
      fromRecordTime: CantonTimestamp,
      toRecordTime: CantonTimestamp,
  )(implicit tc: TraceContext): Future[Unit] = {
    val daysRange = Iterator
      .iterate(dayOf(fromRecordTime))(_.plusDays(1))
      .takeWhile(!_.isAfter(dayOf(toRecordTime)))
      .toSeq
    for {
      existing <- listDatesWithAllPartitions()
      missing = daysRange.filterNot(existing)
      _ <- MonadUtil.sequentialTraverse(missing)(createPartitions)
      _ <- if (missing.nonEmpty) analyzePartitionedTables() else Future.unit
    } yield ()
  }

  lazy val destinationHistory: HistoryBackfilling.DestinationHistory[
    UpdateHistoryResponse
  ] & ImportUpdatesBackfilling.DestinationImportUpdates[UpdateHistoryResponse] =
    new DestinationHistoryImplementation()
}

object UpdateHistory {

  /** @param loadedFromBulkStorage this Scan loads the update history before its
    *   history start from bulk storage instead of backfilling it, import
    *   updates included. That load does not run with update history from
    *   before the cutover to partitioned tables, so it only turns import
    *   update backfilling off without one.
    */
  def create(
      storage: DbStorage,
      domainMigrationId: Long,
      storeName: String,
      participantId: StoreMemberId,
      updateStreamParty: PartyId,
      backfillingRequired: BackfillingRequirement,
      internedStringStore: InternedStringStore,
      keyValueStore: KeyValueStore,
      analyzableTimeWindowDuration: NonNegativeDuration,
      loggerFactory: NamedLoggerFactory,
      enableImportUpdateBackfill: Boolean,
      metrics: HistoryMetrics,
      clock: Clock,
      partitionRunwayDays: Int = 7,
      loadedFromBulkStorage: Boolean = false,
  )(implicit
      initTraceContext: TraceContext,
      ec: ExecutionContext,
      closeContext: CloseContext,
  ): Future[UpdateHistory] = {
    val safeStoreName = String2066.tryCreate(storeName)
    // Notes:
    // - 'ON CONFLICT DO NOTHING RETURNING ...' does not return anything if the row already exists, that's why we are using two separate queries
    for {
      _ <- storage
        .update(
          // unique_party_participant_id_store_name
          sql"""
            insert into update_history_descriptors (party, participant_id, store_name)
            values ($updateStreamParty, $participantId, $safeStoreName)
            on conflict do nothing
           """.asUpdate,
          "create.1",
        )

      newHistoryId <- storage
        .querySingle(
          // unique_party_participant_id_store_name
          sql"""
             select id
             from update_history_descriptors
             where party = $updateStreamParty and participant_id = $participantId and store_name = $safeStoreName
             """.as[Long].headOption,
          "create.2",
        )
        .getOrRaise(
          new RuntimeException(
            s"No row for ($updateStreamParty,$participantId) found, which was just inserted!"
          )
        )
      lastLegacyRecordTime <- readLastLegacyRecordTime(
        storage,
        keyValueStore,
        newHistoryId,
        domainMigrationId,
      )
    } yield new UpdateHistory(
      newHistoryId,
      storage,
      domainMigrationId,
      storeName,
      participantId,
      updateStreamParty,
      backfillingRequired,
      internedStringStore,
      analyzableTimeWindowDuration,
      loggerFactory,
      enableImportUpdateBackfill && !(loadedFromBulkStorage && lastLegacyRecordTime.isEmpty),
      metrics,
      clock,
      partitionRunwayDays,
      lastLegacyRecordTime,
    )
  }

  private def readLastLegacyRecordTime(
      storage: DbStorage,
      keyValueStore: KeyValueStore,
      historyId: Long,
      migrationId: Long,
  )(implicit
      tc: TraceContext,
      ec: ExecutionContext,
      closeContext: CloseContext,
  ): Future[Option[CantonTimestamp]] = {
    val kvKey = lastLegacyRecordTimeKey(historyId)
    for {
      stored <- keyValueStore
        .getValue[Option[CantonTimestamp]](kvKey)
        .map {
          case Right(value) => value
          case Left(err) =>
            throw new IllegalStateException(
              s"FATAL BUG: Failed to decode $kvKey from the db: $err"
            )
        }
        .value
      lastLegacyRecordTime <- stored match {
        case Some(Some(recordTime)) =>
          Future.successful(Some(recordTime))
        case Some(None) =>
          // None was stored explicitly. This can happen for new SVs, that never had data in legacy tables.
          Future.successful(None)
        case None =>
          for {
            computed <- computeLastLegacyRecordTime(storage, historyId, migrationId)
            _ <- keyValueStore.setValue[Option[CantonTimestamp]](kvKey, computed)
          } yield computed
      }
    } yield lastLegacyRecordTime
  }

  def lastLegacyRecordTimeKey(historyId: Long): String =
    s"update_history_last_legacy_record_time_$historyId"

  private def computeLastLegacyRecordTime(
      storage: DbStorage,
      historyId: Long,
      migrationId: Long,
  )(implicit
      tc: TraceContext,
      ec: ExecutionContext,
      closeContext: CloseContext,
  ): Future[Option[CantonTimestamp]] = {
    val legacyTables = updateTables.map(legacyTableName)
    for {
      existingLegacyTables <- filterExistingTables(legacyTables, storage)
      result <-
        if (existingLegacyTables.isEmpty) Future.successful(None)
        else readLastIngestedRecordTime(existingLegacyTables, historyId, migrationId, storage)
    } yield result
  }

  private val updateTables: NonEmpty[Seq[String]] = NonEmpty(
    Seq,
    "update_history_transactions",
    "update_history_assignments",
    "update_history_unassignments",
  )

  private def legacyTableName(table: String): String = s"${table}_legacy"

  private def filterExistingTables(tables: Seq[String], storage: DbStorage)(implicit
      ec: ExecutionContext,
      tc: TraceContext,
      closeContext: CloseContext,
  ): Future[Vector[String]] = {
    import com.digitalasset.canton.resource.DbStorage.Implicits.setParameterArrayString
    storage.query(
      // no index: unnest and to_regclass
      sql"""
          select t
          from unnest(${tables.toArray[String]}) t
          where to_regclass(t) is not null -- checks that the table exists
        """.as[String],
      "tablesExist",
    )
  }

  private def readLastIngestedRecordTime(
      tables: Seq[String],
      historyId: Long,
      domainMigrationId: Long,
      storage: DbStorage,
  )(implicit
      ec: ExecutionContext,
      tc: TraceContext,
      closeContext: CloseContext,
  ): Future[Option[CantonTimestamp]] = {
    // updt_hist_*_hi_mi_rt_di(_legacy)
    val subQueries = tables
      .map { table =>
        SQLActionBuilderChain(
          sql"(select max(record_time) from #$table where history_id = $historyId and migration_id = $domainMigrationId)"
        )
      }
      .reduceOption((acc, next) => acc ++ sql"," ++ next)
      .getOrElse(SQLActionBuilderChain(sql""))
    storage.query(
      (sql"select greatest(" ++ subQueries ++ sql")").toActionBuilder
        .as[Option[CantonTimestamp]]
        .head,
      "readLastIngestedRecordTime",
    )
  }

  def unionAll(queries: NonEmpty[Seq[SQLActionBuilderChain]]): SQLActionBuilderChain =
    queries.reduceLeft(_ ++ sql" union all " ++ _)

  /** `forTable` of each update table (transactions, assignments,
    * unassignments), each in parentheses, combined with `union all`. Only the
    * partitioned tables, not the legacy ones.
    */
  private def unionAllUpdateTables(forTable: String => SQLActionBuilder): SQLActionBuilder =
    unionAll(updateTables.map(table => sql"(" ++ forTable(table) ++ sql")")).toActionBuilder

  // `atOrAfter` or `before` are never expanded into boolean
  // subexpressions by consumers of this type that generate SQL; you
  // must include any needed such filters yourself in `sql`
  private final case class UpdatesFilter(
      sql: SQLActionBuilder,
      atOrAfter: Option[CantonTimestamp] = None,
      before: Option[CantonTimestamp] = None,
  )

  private val PartitionedTables: Seq[String] = Seq(
    "update_history_transactions",
    "update_history_creates",
    "update_history_exercises",
    "update_history_assignments",
    "update_history_unassignments",
  )

  private[store] def analyzeCommand(serverVersionNum: Int): String =
    if (serverVersionNum >= 180000) "analyze only" else "analyze"

  private final case class PartitionDays(existing: Set[LocalDate], missing: Seq[LocalDate])

  private[store] def partitionRunwayEnd(
      daysWithPartitions: Set[LocalDate],
      today: LocalDate,
  ): CantonTimestamp = {
    @tailrec
    def firstDayWithoutPartitions(day: LocalDate): LocalDate =
      if (daysWithPartitions.contains(day)) firstDayWithoutPartitions(day.plusDays(1)) else day

    CantonTimestamp.assertFromInstant(
      firstDayWithoutPartitions(today).atStartOfDay(ZoneOffset.UTC).toInstant
    )
  }

  sealed trait BackfillingRequirement
  object BackfillingRequirement {

    /** This history is guaranteed to have started ingestion early enough
      * such that it didn't miss any update visible to `updateStreamParty`.
      */
    final case object BackfillingNotRequired extends BackfillingRequirement

    /** The ingestion for this history started at a record time, where updates for `updateStreamParty`
      * might already exist. The missing updates at the beginning of the history need to be backfilled,
      * see for example [[ScanHistoryBackfillingTrigger]].
      */
    final case object NeedsBackfilling extends BackfillingRequirement
  }

  final case class UpdateHistoryResponse(
      update: TreeUpdate,
      synchronizerId: SynchronizerId,
  )

  private final case class InternedIdentifier(
      packageId: InternedStringStore.InternedId,
      moduleName: InternedStringStore.InternedId,
      entityName: InternedStringStore.InternedId,
  )

  private final case class InternedEventStrings(
      templateIdPackageId: InternedStringStore.InternedId,
      templateIdModuleName: InternedStringStore.InternedId,
      templateIdEntityName: InternedStringStore.InternedId,
      packageName: InternedStringStore.InternedId,
  )

  case class State(
      initialized: Promise[Unit],
      lastIngestedRecordTime: Option[CantonTimestamp],
  ) {}

  object State {
    def empty(): State = State(
      initialized = Promise[Unit](),
      lastIngestedRecordTime = None,
    )
  }

  sealed trait BackfillingState
  object BackfillingState {
    case object Complete extends BackfillingState
    case class InProgress(updatesComplete: Boolean, importUpdatesComplete: Boolean)
        extends BackfillingState
    case object NotInitialized extends BackfillingState
  }

  private case class SelectFromTransactions(
      rowId: Long,
      updateId: String,
      recordTime: CantonTimestamp,
      participantOffset: String,
      synchronizerId: String,
      migrationId: Long,
      effectiveAt: CantonTimestamp,
      rootEventIds: Seq[String],
      workflowId: Option[String],
      commandId: Option[String],
      externalTransactionHash: Array[Byte],
  )

  case class SelectFromCreateEvents(
      updateRowId: Long,
      eventId: String,
      contractId: String,
      createdAt: CantonTimestamp,
      templatePackageId: String,
      templateModuleName: String,
      templateEntityName: String,
      packageName: String,
      createArguments: String,
      signatories: Option[Seq[String]],
      observers: Option[Seq[String]],
      contractKey: Option[String],
      recordTime: CantonTimestamp,
  ) {

    def toContract[TCId <: ContractId[?], T <: DamlRecord[?]](
        companion: Contract.Companion.Template[TCId, T]
    ): Contract[TCId, T] = {
      Contract
        .fromCreatedEvent(companion)(this.toCreatedEvent.event)
        .getOrElse(
          throw new IllegalStateException(
            s"Stored a contract that cannot be decoded as ${companion.TEMPLATE_ID}: $this"
          )
        )
    }

    def toCreatedEvent: SpliceCreatedEvent = {
      SpliceCreatedEvent(
        eventId,
        recordTime,
        new CreatedEvent(
          /*witnessParties = */ java.util.Collections.emptyList(),
          /*offset = */ 0, // not populated
          /*nodeId = */ EventId.nodeIdFromEventId(eventId),
          /*templateId = */ tid(
            templatePackageId,
            templateModuleName,
            templateEntityName,
          ),
          /* packageName = */ packageName,
          /*contractId = */ contractId,
          /*arguments = */ ProtobufCodec.deserializeValue(createArguments).asRecord().get(),
          /*createdEventBlob = */ ByteString.EMPTY,
          /*interfaceViews = */ java.util.Collections.emptyMap(),
          /*failedInterfaceViews = */ java.util.Collections.emptyMap(),
          /*contractKey = */ contractKey.map(ProtobufCodec.deserializeValue).toJava,
          /*signatories = */ signatories.getOrElse(missingStringSeq).asJava,
          /*observers = */ observers.getOrElse(missingStringSeq).asJava,
          /*createdAt = */ createdAt.toInstant,
          /*acsDelta = */ false,
          /*representativePackageId = */ templatePackageId,
        ),
      )
    }
  }

  object SelectFromCreateEvents {
    implicit def GetResultSelectFromCreateEvents(implicit
        optSeqStringGetResult: GetResult[Option[Seq[String]]]
    ): GetResult[SelectFromCreateEvents] =
      GetResult { prs =>
        import prs.*
        (SelectFromCreateEvents.apply _).tupled(
          (
            <<[Long],
            <<[String],
            <<[String],
            <<[CantonTimestamp],
            <<[String],
            <<[String],
            <<[String],
            <<[String],
            <<[String],
            <<[Option[Seq[String]]],
            <<[Option[Seq[String]]],
            <<[Option[String]],
            <<[CantonTimestamp],
          )
        )
      }
  }

  private case class SelectFromExerciseEvents(
      updateRowId: Long,
      eventId: String,
      childEventIds: Seq[String],
      choice: String,
      templatePackageId: String,
      templateModuleName: String,
      templateEntityName: String,
      contractId: String,
      consuming: Boolean,
      packageName: Option[String],
      argument: String,
      result: String,
      actingParties: Option[Seq[String]],
      interfacePackageId: Option[String],
      interfaceModuleName: Option[String],
      interfaceEntityName: Option[String],
  )

  private case class SelectFromAssignments(
      updateId: String,
      recordTime: CantonTimestamp,
      participantOffset: Long,
      synchronizerId: SynchronizerId,
      migrationId: Long,
      reassignmentCounter: Long,
      sourceDomain: SynchronizerId,
      reassignmentId: String,
      submitter: PartyId,
      contractId: String,
      eventId: String,
      createdAt: CantonTimestamp,
      templatePackageId: String,
      templateModuleName: String,
      templateEntityName: String,
      packageName: String,
      createArguments: String,
      signatories: Option[Seq[String]],
      observers: Option[Seq[String]],
      contractKey: Option[String],
  )

  private case class SelectFromUnassignments(
      updateId: String,
      recordTime: CantonTimestamp,
      participantOffset: Long,
      synchronizerId: SynchronizerId,
      migrationId: Long,
      reassignmentCounter: Long,
      targetDomain: SynchronizerId,
      reassignmentId: String,
      submitter: PartyId,
      contractId: String,
  )

  private case class SelectFromImportUpdates(
      recordTime: CantonTimestamp,
      participantOffset: String,
      synchronizerId: String,
      migrationId: Long,
      effectiveAt: CantonTimestamp,
      workflowId: Option[String],
      commandId: Option[String],
      eventId: String,
      contractId: String,
      createdAt: CantonTimestamp,
      templatePackageId: String,
      templateModuleName: String,
      templateEntityName: String,
      packageName: String,
      createArguments: String,
      signatories: Option[Seq[String]],
      observers: Option[Seq[String]],
      contractKey: Option[String],
  )

  private def tid(packageName: String, moduleName: String, entityName: String) =
    new Identifier(packageName, moduleName, entityName)

  private def tid(
      packageNameOpt: Option[String],
      moduleNameOpt: Option[String],
      entityNameOpt: Option[String],
  ): Option[Identifier] = for {
    packageName <- packageNameOpt
    moduleName <- moduleNameOpt
    entityName <- entityNameOpt
  } yield new Identifier(packageName, moduleName, entityName)

  // Some fields were not stored initially in UpdateHistory tables, but were added to the schema before MainNet launch.
  // Missing values for such fields should only exist in databases for clusters that were started before MainNet launch.
  // We don't care much about these missing values and they are non-optional in the Java API classes,
  // so we read them back as an arbitrary value.
  private def missingString: String = ""
  private def missingStringSeq: Seq[String] = Seq.empty
}

final case class TimestampWithMigrationId(
    timestamp: CantonTimestamp,
    migrationId: Long,
)

object TimestampWithMigrationId {
  implicit val ordering: Ordering[TimestampWithMigrationId] =
    Ordering.by(x => (x.migrationId, x.timestamp))

  implicit val prettyTimestampWithMigrationId: Pretty[TimestampWithMigrationId] =
    prettyOfClass(
      param("timestamp", _.timestamp),
      param("migrationId", _.migrationId),
    )
}

final case class TreeUpdateWithMigrationId(
    update: UpdateHistory.UpdateHistoryResponse,
    migrationId: Long,
)

object TreeUpdateWithMigrationId {
  implicit val ordering: Ordering[TreeUpdateWithMigrationId] = Ordering.by(x =>
    (x.migrationId, x.update.update.recordTime, x.update.synchronizerId.toProtoPrimitive)
  )
}
