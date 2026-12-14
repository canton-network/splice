// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.validator.store.db

import com.digitalasset.canton.lifecycle.CloseContext
import com.digitalasset.canton.logging.{NamedLoggerFactory, NamedLogging}
import com.digitalasset.canton.resource.DbStorage
import com.digitalasset.canton.topology.{ParticipantId, PartyId, UniqueIdentifier}
import com.digitalasset.canton.tracing.TraceContext
import org.lfdecentralizedtrust.splice.environment.ledger.api.TopologyTransactionUpdate
import org.lfdecentralizedtrust.splice.environment.ledger.api.TopologyTransactionUpdate.*
import org.lfdecentralizedtrust.splice.store.db.{
  AcsJdbcTypes,
  StoreDescriptor,
  StoreDescriptorStore,
}
import org.lfdecentralizedtrust.splice.util.FutureUnlessShutdownUtil.futureUnlessShutdownToFuture
import org.lfdecentralizedtrust.splice.util.LegacyOffset
import org.lfdecentralizedtrust.splice.validator.store.PartyToParticipantStore
import slick.dbio.{DBIOAction, Effect, NoStream}
import slick.jdbc.JdbcProfile
import slick.jdbc.canton.ActionBasedSQLInterpolation.Implicits.actionBasedSQLInterpolationCanton

import scala.concurrent.{ExecutionContext, Future}

/** Persists the party to hosting participants mapping, so that the topology metrics
  * resume ingestion from the last ingested offset after a restart instead of re-initializing
  * from a full topology snapshot.
  */
class DbPartyToParticipantStore(
    storage: DbStorage,
    val storeId: Int,
    domainMigrationId: Long,
    val loggerFactory: NamedLoggerFactory,
)(implicit
    val ec: ExecutionContext,
    val closeContext: CloseContext,
) extends PartyToParticipantStore
    with AcsJdbcTypes
    with NamedLogging {
  import DbPartyToParticipantStore.*

  val profile: JdbcProfile = storage.profile.jdbc
  import profile.api.jdbcActionExtensionMethods

  override def lastIngestedOffset()(implicit tc: TraceContext): Future[Option[Long]] =
    storage.query(readOffsetAction(), "partyToParticipant.lastIngestedOffset")

  override def initialize(
      offset: Long,
      parties: Map[PartyId, Seq[ParticipantId]],
  )(implicit tc: TraceContext): Future[Unit] = {
    val insertChunks = parties.toSeq
      .grouped(InitializeChunkSize)
      .map(insertInitialChunk)
      .toSeq
    val insertCounts = initializeCounts(parties)
    storage
      .queryAndUpdate(
        readOffsetAction().flatMap {
          case None =>
            DBIOAction.seq(
              (insertOffsetRow +: insertChunks) ++ insertCounts :+ updateOffset(offset): _*
            )
          case Some(`offset`) =>
            logger.info(
              s"PartyToParticipantStore is already initialized at offset $offset, skipping database actions. This is expected if the SQL query was automatically retried after a transient database error."
            )
            DBIOAction.unit
          case Some(_) =>
            DBIOAction.failed(
              new IllegalStateException("PartyToParticipantStore is already initialized")
            )
        }.transactionally,
        "partyToParticipant.initialize",
      )
  }

  override def ingest(
      updates: Seq[TopologyTransactionUpdate]
  )(implicit tc: TraceContext): Future[Unit] =
    updates.lastOption match {
      case None => Future.unit
      case Some(lastUpdate) =>
        val offset = lastUpdate.offset
        storage
          .queryAndUpdate(
            readOffsetAction().flatMap {
              case None =>
                DBIOAction.failed(
                  new IllegalStateException("PartyToParticipantStore is not initialized")
                )
              case Some(lastIngestedOffset) if offset <= lastIngestedOffset =>
                logger.warn(
                  s"Update offset $offset <= last ingested offset $lastIngestedOffset for PartyToParticipantStore(storeId=$storeId), skipping database actions. This is expected if the SQL query was automatically retried after a transient database error. Otherwise, this is unexpected and most likely caused by two identical PartyToParticipantIngestionService instances ingesting into the same logical database."
                )
                DBIOAction.unit
              case Some(lastIngestedOffset) =>
                val applyEvents = updates
                  .filter(_.offset > lastIngestedOffset)
                  .flatMap(_.events)
                  .map(applyEvent)
                DBIOAction.seq(applyEvents :+ updateOffset(offset): _*)
            }.transactionally,
            "partyToParticipant.ingest",
          )
    }

  override def topologyStats()(implicit
      tc: TraceContext
  ): Future[PartyToParticipantStore.TopologyStats] =
    storage
      .query(
        sql"""select num_parties
              from party_to_participant_party_counts
              where store_id = $storeId
           """
          .as[Long]
          .headOption
          .zip(
            sql"""select participant, num_parties
                  from party_to_participant_participant_counts
                  where store_id = $storeId
               """.as[(String, Long)]
          ),
        "partyToParticipant.topologyStats",
      )
      .map { case (numParties, partiesPerParticipant) =>
        PartyToParticipantStore.TopologyStats(
          numParties.getOrElse(0L),
          partiesPerParticipant.map { case (participant, count) =>
            participantFromDb(participant) -> count
          }.toMap,
        )
      }

  private def readOffsetAction(): DBIOAction[Option[Long], NoStream, Effect.Read] =
    sql"""select last_ingested_offset
          from store_last_ingested_offsets
          where store_id = $storeId and migration_id = $domainMigrationId
       """
      .as[Option[String]]
      .headOption
      .map(_.flatten.map(LegacyOffset.Api.assertFromStringToLong))

  private def insertOffsetRow =
    sql"""insert into store_last_ingested_offsets (store_id, migration_id)
          values ($storeId, $domainMigrationId)
          on conflict do nothing
       """.asUpdate

  // Must run in the same SQL transaction as the changes at the given offset.
  private def updateOffset(offset: Long) =
    sql"""update store_last_ingested_offsets
          set last_ingested_offset = ${lengthLimited(LegacyOffset.Api.fromLong(offset))}
          where store_id = $storeId and migration_id = $domainMigrationId
       """.asUpdate

  private def insertInitialChunk(chunk: Seq[(PartyId, Seq[ParticipantId])]) = {
    val parties = chunk.map(_._1).toArray
    val hostings = chunk.flatMap { case (party, participants) =>
      // Deduplicated so that the participant counts match the hosting participants.
      participants.distinct.map(participant => party -> participantToDb(participant))
    }
    val hostedParties = hostings.map(_._1).toArray
    val hostingParticipants = hostings.map(_._2).toArray
    // Parties without hosting participants are kept with an empty array: they are still in the topology state.
    sql"""insert into party_to_participant_store (store_id, party, participants)
          select $storeId, parties.party, coalesce(hostings.participants, '{}'::text[])
          from unnest($parties) as parties(party)
          left join (
            select party, array_agg(participant) as participants
            from unnest($hostedParties, $hostingParticipants) as h(party, participant)
            group by party
          ) hostings on hostings.party = parties.party
       """.asUpdate
  }

  private def initializeCounts(hostingParticipants: Map[PartyId, Seq[ParticipantId]]) = {
    val numParties = hostingParticipants.size.toLong
    val participantCounts = scala.collection.mutable.HashMap.empty[String, Long]
    hostingParticipants.valuesIterator.foreach { participants =>
      participants.distinct.foreach { participant =>
        val key = participantToDb(participant)
        participantCounts.updateWith(key)(count => Some(count.getOrElse(0L) + 1L))
      }
    }
    val insertPartyCount =
      sql"""insert into party_to_participant_party_counts (store_id, num_parties)
            values ($storeId, $numParties)
         """.asUpdate
    val insertParticipantCounts = participantCounts.toSeq
      .grouped(InitializeChunkSize)
      .map { chunk =>
        val participants = chunk.map(_._1).toArray
        val counts = chunk.map(_._2).toArray
        sql"""insert into party_to_participant_participant_counts (store_id, participant, num_parties)
              select $storeId, participant, num_parties
              from unnest($participants, $counts) as c(participant, num_parties)
           """.asUpdate
      }
      .toSeq
    insertPartyCount +: insertParticipantCounts
  }

  // All CTEs of a statement see the same snapshot, so `existing` is the state before the event is applied.
  // Ingestion is sequential, as the ingestion service applies one batch at a time.
  private def applyEvent(event: Event) = {
    val party = lengthLimited(event.partyId.toProtoPrimitive)
    val participant = lengthLimited(participantToDb(event.participantId))
    event match {
      case _: ParticipantAuthorizationAdded | _: ParticipantAuthorizationChanged |
          _: ParticipantAuthorizationOnboarding =>
        sql"""with existing as (
                select participants
                from party_to_participant_store
                where store_id = $storeId and party = $party
              ), upserted as (
                insert into party_to_participant_store as t (store_id, party, participants)
                values ($storeId, $party, array[$participant::text])
                on conflict (store_id, party) do update
                  set participants = array_append(t.participants, $participant::text)
                  where not ($participant::text = any(t.participants))
              ), party_count as (
                update party_to_participant_party_counts
                set num_parties = num_parties + 1
                where store_id = $storeId
                  and not exists (select 1 from existing)
              )
              insert into party_to_participant_participant_counts as c (store_id, participant, num_parties)
              select $storeId, $participant::text, 1
              where not exists (select 1 from existing where $participant::text = any(participants))
              on conflict (store_id, participant) do update
                set num_parties = c.num_parties + 1
           """.asUpdate
      case _: ParticipantAuthorizationRevoked =>
        // We do not remove the party even if it has no participants left,
        // as it's still in the topology state, even if not hosted anywhere.
        sql"""with existing as (
                select participants
                from party_to_participant_store
                where store_id = $storeId and party = $party
              ), removed as (
                select 1 from existing where $participant::text = any(participants)
              ), upserted as (
                insert into party_to_participant_store as t (store_id, party, participants)
                values ($storeId, $party, '{}'::text[])
                on conflict (store_id, party) do update
                  set participants = array_remove(t.participants, $participant::text)
                  where $participant::text = any(t.participants)
              ), party_count as (
                update party_to_participant_party_counts
                set num_parties = num_parties + 1
                where store_id = $storeId
                  and not exists (select 1 from existing)
              ), decremented as (
                -- `decremented` and the final `delete` both target `party_to_participant_participant_counts`
                -- against the same statement snapshot, so their `num_parties > 1` and `num_parties <= 1`
                -- predicates are mutually exclusive and never modify the same row twice (which PostgreSQL
                -- does not support within a single statement).
                update party_to_participant_participant_counts
                set num_parties = num_parties - 1
                where store_id = $storeId and participant = $participant
                  and num_parties > 1 and exists (select 1 from removed)
              )
              delete from party_to_participant_participant_counts
              where store_id = $storeId and participant = $participant
                and num_parties <= 1 and exists (select 1 from removed)
           """.asUpdate
    }
  }
}

object DbPartyToParticipantStore {

  private val InitializeChunkSize = 10000

  // Matches the representation used in the ledger API topology events.
  private def participantToDb(participantId: ParticipantId): String =
    participantId.uid.toProtoPrimitive

  private def participantFromDb(participant: String): ParticipantId =
    ParticipantId(UniqueIdentifier.tryFromProtoPrimitive(participant))

  // Any change in the store descriptor will lead to the store being re-initialized from a topology snapshot.
  def storeDescriptor(
      validatorParty: PartyId,
      participantId: ParticipantId,
      userVersion: Option[Long],
  ): StoreDescriptor =
    StoreDescriptor(
      version = 1,
      name = "DbPartyToParticipantStore",
      party = validatorParty,
      participant = participantId,
      key = Map(
        "validatorParty" -> validatorParty.toProtoPrimitive
      ),
      userVersion = userVersion,
    )

  def create(
      descriptor: StoreDescriptor,
      domainMigrationId: Long,
      storage: DbStorage,
      loggerFactory: NamedLoggerFactory,
  )(implicit
      ec: ExecutionContext,
      cc: CloseContext,
      tc: TraceContext,
  ): Future[DbPartyToParticipantStore] =
    futureUnlessShutdownToFuture(
      StoreDescriptorStore.getStoreIdForDescriptor(descriptor, storage)
    ).map(storeId =>
      new DbPartyToParticipantStore(storage, storeId, domainMigrationId, loggerFactory)
    )
}
