// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.validator.store

import com.digitalasset.canton.HasExecutionContext
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.lifecycle.FutureUnlessShutdown
import com.digitalasset.canton.logging.SuppressionRule
import com.digitalasset.canton.resource.DbStorage
import com.digitalasset.canton.topology.{ParticipantId, PartyId}
import com.digitalasset.canton.tracing.TraceContext
import org.lfdecentralizedtrust.splice.environment.ledger.api.TopologyTransactionUpdate
import org.lfdecentralizedtrust.splice.environment.ledger.api.TopologyTransactionUpdate.*
import org.lfdecentralizedtrust.splice.store.StoreTestBase
import org.lfdecentralizedtrust.splice.store.db.{SplicePostgresTest, StoreDescriptor}
import org.lfdecentralizedtrust.splice.validator.store.db.DbPartyToParticipantStore
import org.scalatest.matchers.should.Matchers
import org.slf4j.event.Level

import scala.concurrent.Future

class DbPartyToParticipantStoreTest
    extends StoreTestBase
    with Matchers
    with HasExecutionContext
    with SplicePostgresTest {

  private val storeDescriptor =
    DbPartyToParticipantStore.storeDescriptor(
      mkPartyId("validator"),
      mkParticipantId("validator"),
      userVersion = None,
    )

  private def mkStore(
      descriptor: StoreDescriptor = storeDescriptor
  ): Future[PartyToParticipantStore] =
    DbPartyToParticipantStore.create(
      descriptor,
      domainMigrationId = 0L,
      storage,
      loggerFactory,
    )

  private val alice = mkPartyId("alice")
  private val bob = mkPartyId("bob")
  private val p1 = mkParticipantId("p1")
  private val p2 = mkParticipantId("p2")

  private def update(offset: Long, events: TopologyTransactionUpdate.Event*) =
    TopologyTransactionUpdate(offset, dummyDomain, CantonTimestamp.Epoch, events)

  private def ingest(
      store: PartyToParticipantStore,
      updates: TopologyTransactionUpdate*
  ): Future[Unit] =
    withoutRepeatedIngestionWarning(store.ingest(updates))

  private def stats(numParties: Long, numPartiesPerParticipant: (ParticipantId, Long)*) =
    PartyToParticipantStore.TopologyStats(numParties, numPartiesPerParticipant.toMap)

  private val noStats = stats(0)

  // Reference model of the topology state: parties stay in the state when their last participant is revoked.
  private def applyToModel(
      model: Map[PartyId, Set[ParticipantId]],
      event: TopologyTransactionUpdate.Event,
  ): Map[PartyId, Set[ParticipantId]] = {
    val current = model.getOrElse(event.partyId, Set.empty)
    event match {
      case _: ParticipantAuthorizationRevoked =>
        model.updated(event.partyId, current - event.participantId)
      case _ => model.updated(event.partyId, current + event.participantId)
    }
  }

  private def statsOf(model: Map[PartyId, Iterable[ParticipantId]]) =
    PartyToParticipantStore.TopologyStats(
      model.size.toLong,
      model.values.flatMap(_.toSet).groupMapReduce(identity)(_ => 1L)(_ + _),
    )

  "DbPartyToParticipantStore" should {

    "be uninitialized initially" in {
      for {
        store <- mkStore()
        offset <- store.lastIngestedOffset()
        topologyStats <- store.topologyStats()
      } yield {
        offset shouldBe None
        topologyStats shouldBe noStats
      }
    }

    "return the stats of the initial state" in {
      for {
        store <- mkStore()
        _ <- store.initialize(10, Map(alice -> Seq(p1, p2), bob -> Seq(p1)))
        offset <- store.lastIngestedOffset()
        topologyStats <- store.topologyStats()
      } yield {
        offset shouldBe Some(10)
        topologyStats shouldBe stats(2, p1 -> 2, p2 -> 1)
      }
    }

    "count parties without hosting participants and duplicate participants once in the initial state" in {
      for {
        store <- mkStore()
        _ <- store.initialize(10, Map(alice -> Seq(p1, p1), bob -> Seq.empty))
        topologyStats <- store.topologyStats()
      } yield topologyStats shouldBe stats(2, p1 -> 1)
    }

    "reject a second initialization" in {
      for {
        store <- mkStore()
        _ <- store.initialize(10, Map.empty)
        result <- store.initialize(11, Map.empty).failed
      } yield result shouldBe an[IllegalStateException]
    }

    "reject ingestion before initialization" in {
      for {
        store <- mkStore()
        result <- store.ingest(Seq(update(11, ParticipantAuthorizationAdded(alice, p1)))).failed
      } yield result shouldBe an[IllegalStateException]
    }

    "apply added, onboarding, changed and revoked events" in {
      for {
        store <- mkStore()
        _ <- store.initialize(10, Map(alice -> Seq(p1)))
        _ <- ingest(
          store,
          update(11, ParticipantAuthorizationOnboarding(alice, p2)),
          update(12, ParticipantAuthorizationAdded(bob, p2)),
        )
        afterAdd <- store.topologyStats()
        _ <- ingest(
          store,
          update(
            13,
            ParticipantAuthorizationChanged(alice, p2),
            ParticipantAuthorizationRevoked(alice, p1),
          ),
          update(14, ParticipantAuthorizationRevoked(bob, p2)),
        )
        afterRevoke <- store.topologyStats()
        offset <- store.lastIngestedOffset()
      } yield {
        afterAdd shouldBe stats(2, p1 -> 1, p2 -> 2)
        afterRevoke shouldBe stats(2, p2 -> 1)
        offset shouldBe Some(14)
      }
    }

    "be idempotent for events already reflected in the initial state" in {
      for {
        store <- mkStore()
        _ <- store.initialize(10, Map(alice -> Seq(p1)))
        _ <- ingest(
          store,
          update(11, ParticipantAuthorizationAdded(alice, p1)),
          update(12, ParticipantAuthorizationRevoked(bob, p1)),
        )
        topologyStats <- store.topologyStats()
      } yield topologyStats shouldBe stats(2, p1 -> 1)
    }

    "skip batches that were already ingested" in {
      val batch = Seq(update(11, ParticipantAuthorizationAdded(bob, p1)))
      for {
        store <- mkStore()
        _ <- store.initialize(10, Map(alice -> Seq(p1)))
        _ <- ingest(store, batch*)
        // The test storage runs every write twice, so the warning is logged once per run.
        _ <- loggerFactory.assertLogsSeq(SuppressionRule.LevelAndAbove(Level.WARN))(
          store.ingest(batch),
          entries => {
            entries should not be empty
            forEvery(entries)(
              _.warningMessage should include("Update offset 11 <= last ingested offset 11")
            )
          },
        )
        offset <- store.lastIngestedOffset()
        topologyStats <- store.topologyStats()
      } yield {
        offset shouldBe Some(11)
        topologyStats shouldBe stats(2, p1 -> 2)
      }
    }

    "skip already ingested updates within a partially overlapping batch" in {
      for {
        store <- mkStore()
        _ <- store.initialize(10, Map(alice -> Seq(p1)))
        _ <- ingest(store, update(11, ParticipantAuthorizationRevoked(alice, p1)))
        // Offset 11 was already ingested; replaying an Add at offset 10 or 11 must be skipped,
        // while offset 12 is applied.
        _ <- ingest(
          store,
          update(10, ParticipantAuthorizationAdded(alice, p1)),
          update(11, ParticipantAuthorizationAdded(alice, p1)),
          update(12, ParticipantAuthorizationAdded(bob, p2)),
        )
        offset <- store.lastIngestedOffset()
        topologyStats <- store.topologyStats()
      } yield {
        offset shouldBe Some(12)
        topologyStats shouldBe stats(2, p2 -> 1)
      }
    }

    "accept an empty batch" in {
      for {
        store <- mkStore()
        _ <- store.initialize(10, Map(alice -> Seq(p1)))
        _ <- ingest(store)
        offset <- store.lastIngestedOffset()
        topologyStats <- store.topologyStats()
      } yield {
        offset shouldBe Some(10)
        topologyStats shouldBe stats(1, p1 -> 1)
      }
    }

    "keep the stats consistent with the topology state on ingestion" in {
      val charlie = mkPartyId("charlie")
      val dave = mkPartyId("dave")
      val initial = Map(alice -> Seq(p1), bob -> Seq.empty[ParticipantId])
      val batches = Seq(
        // new party, and duplicate add of an existing hosting
        update(11, ParticipantAuthorizationAdded(charlie, p2)),
        update(
          12,
          ParticipantAuthorizationAdded(alice, p1),
          ParticipantAuthorizationChanged(alice, p1),
        ),
        // revoke of a participant that does not host the party, and of an unknown party
        update(
          13,
          ParticipantAuthorizationRevoked(bob, p2),
          ParticipantAuthorizationRevoked(dave, p1),
        ),
        // the same participant is added and revoked within a single update
        update(
          14,
          ParticipantAuthorizationOnboarding(bob, p2),
          ParticipantAuthorizationRevoked(bob, p2),
        ),
        // the last party hosted on p2 is revoked twice, then a party is added to it again
        update(
          15,
          ParticipantAuthorizationRevoked(charlie, p2),
          ParticipantAuthorizationRevoked(charlie, p2),
        ),
        update(16, ParticipantAuthorizationAdded(dave, p2)),
      )
      val expected = batches
        .scanLeft(initial.view.mapValues(_.toSet).toMap)((model, batch) =>
          batch.events.foldLeft(model)(applyToModel)
        )
        .drop(1)
        .map(statsOf)
      for {
        store <- mkStore()
        _ <- store.initialize(10, initial)
        actual <- batches.foldLeft(
          Future.successful(Seq.empty[PartyToParticipantStore.TopologyStats])
        ) { case (acc, batch) =>
          for {
            results <- acc
            _ <- ingest(store, batch)
            topologyStats <- store.topologyStats()
          } yield results :+ topologyStats
        }
      } yield {
        actual shouldBe expected
        actual.lastOption shouldBe Some(stats(4, p1 -> 1, p2 -> 1))
      }
    }

    "initialize with more parties than fit in a single insert" in {
      val parties = (1 to 25000).map(index => mkPartyId(s"party$index"))
      val initial = parties.zipWithIndex.map { case (party, index) =>
        party -> (if (index % 3 == 0) Seq.empty else Seq(p1, p2))
      }.toMap
      for {
        store <- mkStore()
        _ <- store.initialize(10, initial)
        topologyStats <- store.topologyStats()
      } yield topologyStats shouldBe stats(25000, p1 -> 16666, p2 -> 16666)
    }

    "start uninitialized when the userVersion is bumped, and keep the old data" in {
      for {
        oldStore <- mkStore()
        _ <- oldStore.initialize(10, Map(alice -> Seq(p1)))
        newStore <- mkStore(storeDescriptor.copy(userVersion = Some(1L)))
        newOffset <- newStore.lastIngestedOffset()
        newStats <- newStore.topologyStats()
        oldOffset <- oldStore.lastIngestedOffset()
        oldStats <- oldStore.topologyStats()
      } yield {
        newOffset shouldBe None
        newStats shouldBe noStats
        oldOffset shouldBe Some(10)
        oldStats shouldBe stats(1, p1 -> 1)
      }
    }
  }

  override protected def cleanDb(
      storage: DbStorage
  )(implicit traceContext: TraceContext): FutureUnlessShutdown[?] =
    resetAllAppTables(storage)
}
