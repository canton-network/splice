// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.store
package bulk

import cats.data.NonEmptyList
import com.digitalasset.canton.config.RequireTypes.PositiveInt
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.logging.{NamedLoggerFactory, NamedLogging}
import com.digitalasset.canton.tracing.TraceContext
import io.circe.Codec
import io.circe.generic.semiauto.deriveCodec
import io.grpc.{Status, StatusRuntimeException}
import org.apache.pekko.NotUsed
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.stream.scaladsl.Source
import org.lfdecentralizedtrust.splice.http.v0.definitions as httpApi
import org.lfdecentralizedtrust.splice.scan.admin.http.ProtobufJsonScanHttpEncodings
import org.lfdecentralizedtrust.splice.scan.config.ScanStorageConfig
import org.lfdecentralizedtrust.splice.scan.store.bulk.backfilling.BackfillingProgress
import org.lfdecentralizedtrust.splice.scan.store.historystart.{HistoryReadiness, HistoryStart}
import org.lfdecentralizedtrust.splice.store.{KeyValueStore, S3BucketConnection, UpdateHistory}
import org.lfdecentralizedtrust.splice.util.{EventId, ValueJsonCodecProtobuf as ProtobufCodec}

import scala.concurrent.duration.*
import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal

final class AcsSnapshotSeed(
    storageConfig: ScanStorageConfig,
    updateHistory: UpdateHistory,
    historyReadiness: HistoryReadiness,
    peerBackfillingProgress: BackfillingProgress,
    bulkStorageReader: BulkStorageReader,
    committedConnection: S3BucketConnection,
    maxLineBytes: Int,
    val insertBatchSize: PositiveInt,
    override val loggerFactory: NamedLoggerFactory,
)(implicit actorSystem: ActorSystem, ec: ExecutionContext)
    extends NamedLogging {

  import AcsSnapshotSeed.*

  private def genesisSegmentEnd(): Future[Option[CantonTimestamp]] =
    bulkStorageReader
      .getCommittedSegmentAfter(CantonTimestamp.MinValue)
      .map(_.filter(_.fromTimestamp == CantonTimestamp.MinValue).map(_.toTimestamp))

  def state()(implicit tc: TraceContext): Future[State] =
    historyReadiness.historyStart().flatMap {
      case None => waiting("the history start to be known")
      case Some(HistoryStart.Genesis) => Future.successful(State.NotNeeded)
      case Some(start: HistoryStart.From) =>
        for {
          loaded <- historyReadiness.isUpdateHistoryLoaded
          copied <- peerBackfillingProgress.isComplete
          state <-
            if (!copied) waiting("the bulk storage objects to be copied from the peers")
            else if (!loaded) waiting("the update history to be loaded from bulk storage")
            else
              startOfWindow match {
                case None => waiting("the start of the analyzable time window to be known")
                case Some(windowStart) =>
                  currentMigrationStart().flatMap {
                    case None => waiting("an update of the current migration")
                    case Some(migrationStart) =>
                      genesisSegmentEnd().flatMap { genesisEnd =>
                        seedAt(
                          storageConfig,
                          windowStart,
                          genesisEnd,
                          migrationStart,
                          start.firstOwnSegmentStart(storageConfig),
                        ) match {
                          case Seed.FromGenesis =>
                            Future.successful(State.Ready(Seed.FromGenesis))
                          case seed @ Seed.At(at) =>
                            snapshotObjects(at).flatMap {
                              case None => waiting(s"the ACS snapshot at $at in bulk storage")
                              case Some(_) => Future.successful(State.Ready(seed))
                            }
                        }
                      }
                  }
              }
        } yield state
    }

  def objects(at: CantonTimestamp): Future[Seq[String]] =
    snapshotObjects(at).map {
      case None =>
        throw new IllegalStateException(
          s"The ACS snapshot at $at is not in committed bulk storage, although it was there when this seed started: " +
            "Scan never deletes committed objects, so the bucket was changed or objects were deleted outside of Scan. " +
            "Not marking the ACS snapshots as seeded, as that would start them from an incomplete snapshot."
        )
      case Some(keys) => BulkStorageUpdateDecoder.objectsInOrder("ACS", keys)
    }

  def contracts(objectKey: String): Source[AcsSnapshotStore.SeedContract, NotUsed] =
    BulkStorageUpdateDecoder.decodeLines(
      objectKey,
      Source.lazyFutureSource(() => committedConnection.readObject(objectKey)),
      maxLineBytes,
      readTimeout,
    )(decodeACSSnapshotLine)

  private def currentMigrationStart()(implicit
      tc: TraceContext
  ): Future[Option[MigrationStart]] =
    if (updateHistory.domainMigrationId == 0L) Future.successful(Some(MigrationStart.Genesis))
    else
      updateHistory
        .getRecordTimeRange(updateHistory.domainMigrationId)
        .map(_.map(range => MigrationStart.AfterEarlierMigrations(range.min)))

  private def startOfWindow: Option[CantonTimestamp] =
    updateHistory.startAnalyzableTimeWindow.orElse(
      Option.when(updateHistory.analyzableTimeWindowIsUnlimited)(CantonTimestamp.MinValue)
    )

  private def snapshotObjects(at: CantonTimestamp): Future[Option[Seq[String]]] =
    bulkStorageReader
      .getCommittedObjectsForAcsSnapshotAt(
        at,
        NonEmptyList.one(ScanStorageConfig.Encoding.ProtobufJson),
      )
      .map(snapshot => Option(snapshot.objects.map(_.key)))
      .recover {
        case e: StatusRuntimeException if e.getStatus.getCode == Status.Code.NOT_FOUND => None
      }

  private def waiting(what: String)(implicit tc: TraceContext): Future[State] = {
    logger.debug(s"Waiting for $what before seeding the ACS snapshots")
    Future.successful(State.Waiting(what))
  }
}

object AcsSnapshotSeed {

  def seededKvStoreKey(historyId: Long) = s"acs_snapshot_seeded_$historyId"

  def objectsInsertedKvStoreKey(historyId: Long) = s"acs_snapshot_seed_objects_inserted_$historyId"

  private val readTimeout: FiniteDuration = 1.minute

  final class Progress(kvProvider: ScanKeyValueProvider, historyId: Long) {

    def seedState()(implicit
        tc: TraceContext,
        ec: ExecutionContext,
    ): Future[Option[SeedState]] =
      kvProvider.store
        .readValueAndLogOnDecodingFailure[SeedState](seededKvStoreKey(historyId))
        .value

    def startSeedingProgress(at: CantonTimestamp)(implicit
        tc: TraceContext,
        ec: ExecutionContext,
    ): Future[Unit] =
      for {
        _ <- markObjectsInserted(at, 0)
        _ <- kvProvider.store.setValue(
          seededKvStoreKey(historyId),
          SeedState(at, finishedSeeding = false),
        )
      } yield ()

    def markSeeded(at: CantonTimestamp)(implicit tc: TraceContext): Future[Unit] =
      kvProvider.store.setValue(seededKvStoreKey(historyId), SeedState(at, finishedSeeding = true))

    def objectsInserted(at: CantonTimestamp)(implicit
        tc: TraceContext,
        ec: ExecutionContext,
    ): Future[Int] =
      kvProvider.store
        .readValueAndLogOnDecodingFailure[ObjectsInserted](objectsInsertedKvStoreKey(historyId))
        .value
        .map(_.filter(_.at == at).fold(0)(_.objects))

    def markObjectsInserted(at: CantonTimestamp, objects: Int)(implicit
        tc: TraceContext
    ): Future[Unit] =
      kvProvider.store.setValue(objectsInsertedKvStoreKey(historyId), ObjectsInserted(at, objects))
  }

  final case class SeedState(at: CantonTimestamp, finishedSeeding: Boolean)
  object SeedState {
    import KeyValueStore.timestampCodec
    implicit val codec: Codec[SeedState] = deriveCodec[SeedState]
  }

  final case class ObjectsInserted(at: CantonTimestamp, objects: Int)
  object ObjectsInserted {
    import KeyValueStore.timestampCodec
    implicit val codec: Codec[ObjectsInserted] = deriveCodec[ObjectsInserted]
  }

  sealed trait Seed
  object Seed {
    case object FromGenesis extends Seed
    final case class At(time: CantonTimestamp) extends Seed
  }

  sealed trait State
  object State {
    case object NotNeeded extends State
    final case class Waiting(what: String) extends State
    final case class Ready(seed: Seed) extends State
  }

  sealed trait MigrationStart
  object MigrationStart {
    case object Genesis extends MigrationStart
    final case class AfterEarlierMigrations(firstRecordTime: CantonTimestamp) extends MigrationStart
  }

  def seedAt(
      storageConfig: ScanStorageConfig,
      startOfWindow: CantonTimestamp,
      genesisSegmentEnd: Option[CantonTimestamp],
      migrationStart: MigrationStart,
      firstOwnSegmentStart: CantonTimestamp,
  ): Seed = {
    val atOrBeforeWindow =
      if (startOfWindow == CantonTimestamp.MinValue) CantonTimestamp.MinValue
      else storageConfig.computeBulkSnapshotTimeAtOrBefore(startOfWindow)
    migrationStart match {
      case MigrationStart.Genesis =>
        val at = atOrBeforeWindow min firstOwnSegmentStart
        if (at == CantonTimestamp.MinValue || genesisSegmentEnd.exists(at < _)) Seed.FromGenesis
        else Seed.At(at)
      case MigrationStart.AfterEarlierMigrations(firstRecordTime) =>
        Seed.At(
          (atOrBeforeWindow max storageConfig.computeBulkSnapshotTimeAfter(
            firstRecordTime
          )) min firstOwnSegmentStart
        )
    }
  }

  private[bulk] def decodeACSSnapshotLine(
      objectKey: String,
      lineNumber: Long,
      line: String,
  ): AcsSnapshotStore.SeedContract = {
    def fail(cause: Throwable) =
      throw new IllegalStateException(
        s"Cannot decode line $lineNumber of bulk storage object $objectKey: ${cause.getMessage}",
        cause,
      )
    io.circe.parser.decode[httpApi.ActiveContract](line) match {
      case Left(err) => fail(err)
      case Right(contract) =>
        try seedContract(contract)
        catch { case NonFatal(e) => fail(e) }
    }
  }

  def seedContract(contract: httpApi.ActiveContract): AcsSnapshotStore.SeedContract = {
    // Bulk snapshots carry no node id, and no update id for contracts created in earlier migrations, so this is a placeholder event id.
    // It is neither included in bulk storage nor in ACS v2 responses, which keeps them BFT-safe.
    val eventId = EventId.prefixedFromUpdateIdAndNodeId(
      contract.createdInUpdateId.getOrElse(contract.contractId),
      0,
    )
    val event = ProtobufJsonScanHttpEncodings.httpToJavaCreatedEvent(
      httpApi.CreatedEvent(
        "created_event",
        eventId,
        contract.contractId,
        contract.templateId,
        contract.packageName,
        contract.createArguments,
        contract.createdAt,
        contract.signatories,
        contract.observers,
      )
    )
    val createdAt = CantonTimestamp.assertFromInstant(contract.createdAt.toInstant)
    AcsSnapshotStore.SeedContract(
      contractId = contract.contractId,
      eventId = eventId,
      // Bulk snapshots carry no record time, so this stores the ledger effective time as record time, or MinValue for contracts
      // created in earlier migrations. The only reader today is the MinValue check in javaToHttpActiveContract,
      // but any later reader of record_time would get a wrong time for the contracts of a seeded snapshot.
      recordTime = contract.createdInUpdateId.fold(CantonTimestamp.MinValue)(_ => createdAt),
      templateId = event.getTemplateId,
      packageName = contract.packageName,
      createArguments = ProtobufCodec.serializeValue(event.getArguments),
      createdAt = createdAt,
      signatories = contract.signatories,
      observers = contract.observers,
    )
  }
}
