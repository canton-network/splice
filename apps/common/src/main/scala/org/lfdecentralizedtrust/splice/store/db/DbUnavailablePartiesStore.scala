// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.store.db

import com.digitalasset.canton.config.NonNegativeFiniteDuration
import com.digitalasset.canton.lifecycle.CloseContext
import com.digitalasset.canton.logging.{ErrorLoggingContext, NamedLoggerFactory, NamedLogging}
import com.digitalasset.canton.resource.DbStorage
import com.digitalasset.canton.resource.DbStorage.SQLActionBuilderChain
import com.digitalasset.canton.time.Clock
import com.digitalasset.canton.topology.PartyId
import com.digitalasset.canton.tracing.TraceContext
import org.lfdecentralizedtrust.splice.store.UnavailablePartiesStore
import org.lfdecentralizedtrust.splice.store.db.AsUpdateReturning.`SQLActionBuilder asUpdateReturning`
import org.lfdecentralizedtrust.splice.util.FutureUnlessShutdownUtil.futureUnlessShutdownToFuture
import slick.jdbc.JdbcProfile
import slick.jdbc.canton.ActionBasedSQLInterpolation.Implicits.actionBasedSQLInterpolationCanton
import slick.jdbc.canton.SQLActionBuilder
import scala.concurrent.duration.*

import scala.concurrent.{ExecutionContext, Future}

class DbUnavailablePartiesStore(
    storage: DbStorage,
    val storeId: Int,
    baseDuration: NonNegativeFiniteDuration,
    maxIgnoreDuration: NonNegativeFiniteDuration,
    clock: Clock,
    protectedParties: Set[PartyId] = Set.empty,
    val loggerFactory: NamedLoggerFactory,
    baseJitter: NonNegativeFiniteDuration = NonNegativeFiniteDuration.Zero,
)(implicit
    val ec: ExecutionContext,
    val loggingContext: ErrorLoggingContext,
    val closeContext: CloseContext,
) extends UnavailablePartiesStore
    with Queries
    with NamedLogging {

  val profile: JdbcProfile = storage.profile.jdbc

  private val baseMicros = baseDuration.underlying.toMicros
  private val maxMicros = maxIgnoreDuration.underlying.toMicros
  private val jitterMicros = baseJitter.underlying.toMicros
  // Marks configured ignored parties: the largest FiniteDuration (~292 years), i.e. never expiring
  private val permanentMicros = Long.MaxValue.nanos.toMicros

  override def addParties(
      parties: Seq[PartyId]
  )(implicit tc: TraceContext): Future[UnavailablePartiesStore.Added] = {
    val partiesToIgnore = parties.toSet -- protectedParties
    addPartiesAt(partiesToIgnore.toSeq, clock.now.toMicros).map(
      UnavailablePartiesStore.Added(partiesToIgnore, _)
    )
  }

  override def listParties()(implicit tc: TraceContext): Future[Seq[PartyId]] =
    listPartiesAt(clock.now.toMicros)

  /** Anti-join condition for batch queries, to be appended to a where clause: excludes rows where
    * one of the party fields is currently unavailable. The field expressions are interpolated
    * into the SQL as-is, so only pass string literals, never user input.
    */
  def excludeUnavailableClause(
      partyFields: Seq[String],
      partyArrayFields: Seq[String] = Seq.empty,
  ): SQLActionBuilder = {
    val nowMicros = clock.now.toMicros
    // The active parties are wrapped in a subquery with OFFSET 0. OFFSET 0 is an optimizer fence: it stops
    // Postgres from flattening the subquery into the anti-join, so the active parties are hashed once instead
    // of being probed by primary key once per candidate row.
    val scalarClauses = partyFields.map(f => sql""" and not exists (
          select 1 from (
            select party from dso_unavailable_parties
            where store_id = $storeId
              and updated_at + ignore_duration > $nowMicros
            offset 0) u
          where u.party = #$f)""")
    val arrayClauses = partyArrayFields.map(f => sql""" and not exists (
          select 1 from dso_unavailable_parties u
          where u.store_id = $storeId
            and u.updated_at + u.ignore_duration > $nowMicros
            and u.party in (select jsonb_array_elements_text(#$f)))""")
    (scalarClauses ++ arrayClauses)
      .foldLeft(SQLActionBuilderChain(sql""))(_ ++ _)
      .toActionBuilder
  }

  /** Adds or updates parties only outside the ignore window.
    *  a. For new parties, it sets updated_at to now and the ignore_duration to base_duration plus a random jitter
    *     in [0, baseJitter), capped at max_ignore_duration, so that parties marked together do not all become eligible again at the same time.
    *  b. For existing parties, it updates updated_at to now and doubles the ignore_duration (up to max_ignore_duration)
    */
  private[splice] def addPartiesAt(parties: Seq[PartyId], nowMicros: Long)(implicit
      tc: TraceContext
  ): Future[Int] =
    if (parties.isEmpty) Future.successful(0)
    else {
      val partyArray = parties.distinct.toArray
      logger.debug(s"Marking ${partyArray.length} parties as unavailable at $nowMicros")
      storage
        .update(
          sql"""insert into dso_unavailable_parties
                  (party, updated_at, ignore_duration, store_id)
                select u.party, $nowMicros, least($baseMicros + (random() * $jitterMicros)::bigint, $maxMicros), $storeId
                from unnest($partyArray) as u(party)
                on conflict (store_id, party) do update
                  set updated_at = excluded.updated_at,
                      ignore_duration = least(
                            dso_unavailable_parties.ignore_duration * 2,
                            $maxMicros)
                  where dso_unavailable_parties.updated_at + dso_unavailable_parties.ignore_duration <= excluded.updated_at
             """.asUpdate,
          "addParties",
        )
    }

  /** Brings the table in line with the configuration, to be run once at startup:
    * configured ignored parties are ignored permanently, protected parties never are,
    * and entries of old stores (e.g. from earlier store descriptors) are removed.
    */
  def syncWithConfig(configuredIgnoredParties: Set[PartyId])(implicit
      tc: TraceContext
  ): Future[Unit] = {
    val ignoredButProtected = configuredIgnoredParties.intersect(protectedParties)
    if (ignoredButProtected.nonEmpty)
      logger.warn(
        s"Configured ignored parties are protected and will not be ignored: $ignoredButProtected"
      )
    for {
      _ <- syncConfiguredParties((configuredIgnoredParties -- protectedParties).toSeq)
      removedProtected <- removeParties(protectedParties.toSeq)
      removedOldStores <- removeOldStores()
    } yield {
      if (removedProtected.nonEmpty)
        logger.info(s"Removed protected parties from the unavailable parties: $removedProtected")
      if (removedOldStores > 0)
        logger.info(s"Removed $removedOldStores unavailable parties entries of old stores")
    }
  }

  // Ignores the configured parties permanently, and releases previously configured parties that are no longer in the list
  def syncConfiguredParties(
      parties: Seq[PartyId]
  )(implicit tc: TraceContext): Future[Unit] =
    syncConfiguredPartiesAt(parties, clock.now.toMicros)

  private[splice] def syncConfiguredPartiesAt(parties: Seq[PartyId], nowMicros: Long)(implicit
      tc: TraceContext
  ): Future[Unit] = {
    val partyArray = parties.distinct.toArray
    for {
      ensured <- storage.update(
        sql"""insert into dso_unavailable_parties
                (party, updated_at, ignore_duration, store_id)
              select u.party, $nowMicros, $permanentMicros, $storeId
              from unnest($partyArray) as u(party)
              on conflict (store_id, party) do update
                set updated_at = excluded.updated_at,
                    ignore_duration = excluded.ignore_duration
                where dso_unavailable_parties.ignore_duration <> excluded.ignore_duration
           """.asUpdate,
        "syncConfiguredParties.ensure",
      )
      released <- storage
        .queryAndUpdate(
          sql"""delete from dso_unavailable_parties
                where store_id = $storeId
                  and ignore_duration = $permanentMicros
                  and party <> all($partyArray)
                returning party""".asUpdateReturning[PartyId],
          "syncConfiguredParties.release",
        )
        .map(_.toSeq)
    } yield {
      if (ensured > 0)
        logger.info(s"Ignoring $ensured configured parties permanently")
      if (released.nonEmpty)
        logger.info(s"Released configured parties that are no longer ignored: $released")
    }
  }

  // Removes the entries of other stores with the same name, party and participant, e.g. left over from earlier store descriptor versions
  def removeOldStores()(implicit tc: TraceContext): Future[Int] =
    storage.update(
      sql"""delete from dso_unavailable_parties u
            using store_descriptors old, store_descriptors own
            where u.store_id = old.id
              and own.id = $storeId
              and old.id <> own.id
              and old.descriptor->>'name' = own.descriptor->>'name'
              and old.descriptor->>'party' = own.descriptor->>'party'
              and old.descriptor->>'participant' = own.descriptor->>'participant'""".asUpdate,
      "removeOldStores",
    )

  // Removes specific parties from the table upon successful transaction processing, except permanently ignored ones.
  def removeParties(parties: Seq[PartyId])(implicit tc: TraceContext): Future[Seq[PartyId]] =
    if (parties.isEmpty) Future.successful(Seq.empty)
    else {
      val partyArray = parties.distinct.toArray
      storage
        .queryAndUpdate(
          sql"""delete from dso_unavailable_parties
                where party = any($partyArray) and store_id = $storeId
                  and ignore_duration <> $permanentMicros
                returning party""".asUpdateReturning[PartyId],
          "removeParties",
        )
        .map(_.toSeq)
    }

  // List all parties for which updated_at + ignore_duration > nowMicros.
  private[splice] def listPartiesAt(nowMicros: Long)(implicit
      tc: TraceContext
  ): Future[Seq[PartyId]] =
    storage.query(
      sql"""select party
            from dso_unavailable_parties
            where updated_at + ignore_duration > $nowMicros and store_id = $storeId""".as[PartyId],
      "listParties",
    )
}

object DbUnavailablePartiesStore {
  def apply(
      storeDescriptor: StoreDescriptor,
      storage: DbStorage,
      baseDuration: NonNegativeFiniteDuration,
      maxIgnoreDuration: NonNegativeFiniteDuration,
      clock: Clock,
      protectedParties: Set[PartyId],
      loggerFactory: NamedLoggerFactory,
      baseJitter: NonNegativeFiniteDuration = NonNegativeFiniteDuration.Zero,
  )(implicit
      ec: ExecutionContext,
      lc: ErrorLoggingContext,
      cc: CloseContext,
      tc: TraceContext,
  ): Future[DbUnavailablePartiesStore] =
    StoreDescriptorStore
      .getStoreIdForDescriptor(storeDescriptor, storage)
      .map(storeId =>
        new DbUnavailablePartiesStore(
          storage,
          storeId,
          baseDuration,
          maxIgnoreDuration,
          clock,
          protectedParties,
          loggerFactory,
          baseJitter,
        )
      )
}
