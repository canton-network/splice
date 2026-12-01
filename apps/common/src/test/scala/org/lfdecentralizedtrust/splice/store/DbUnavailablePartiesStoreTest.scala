// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.store

import com.digitalasset.canton.HasExecutionContext
import com.digitalasset.canton.config.NonNegativeFiniteDuration
import com.digitalasset.canton.lifecycle.FutureUnlessShutdown
import com.digitalasset.canton.resource.DbStorage
import com.digitalasset.canton.topology.PartyId
import com.digitalasset.canton.tracing.TraceContext
import com.digitalasset.canton.util.MonadUtil
import org.lfdecentralizedtrust.splice.store.db.{
  DbUnavailablePartiesStore,
  SplicePostgresTest,
  StoreDescriptor,
}
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration.*

class DbUnavailablePartiesStoreTest
    extends StoreTestBase
    with Matchers
    with HasExecutionContext
    with SplicePostgresTest {

  private val storeDescriptor = StoreDescriptor(
    version = 1,
    name = "DbUnavailablePartiesStoreTest",
    party = dsoParty,
    participant = mkParticipantId("participant"),
    key = Map(),
  )

  private val storeDescriptor2 = storeDescriptor.copy(version = 2)

  private val baseDuration = NonNegativeFiniteDuration(1.second)
  private val maxIgnoreDuration = NonNegativeFiniteDuration(4.seconds)
  private val oneSecond = 1_000_000L

  private def atSeconds(seconds: Long): Long = seconds * oneSecond

  private def mkStore(
      descriptor: StoreDescriptor = storeDescriptor,
      protectedParties: Set[PartyId] = Set.empty,
  ) =
    DbUnavailablePartiesStore(
      descriptor,
      storage,
      baseDuration,
      maxIgnoreDuration,
      wallClock,
      protectedParties,
      loggerFactory,
    )

  "DbUnavailablePartiesStore" should {

    "syncWithConfig" should {

      "ignore configured parties, drop protected parties and entries of old stores" in {
        for {
          store <- mkStore(protectedParties = Set(userParty(2)))
          oldStore <- mkStore(storeDescriptor2)
          _ <- store.addPartiesAt(Seq(userParty(2), userParty(3)), atSeconds(0))
          _ <- oldStore.addPartiesAt(Seq(userParty(4)), atSeconds(0))
          _ <- store.syncWithConfig(Set(userParty(1)))
          parties <- store.listPartiesAt(atSeconds(0))
          oldParties <- oldStore.listPartiesAt(atSeconds(0))
        } yield {
          parties should contain theSameElementsAs Seq(userParty(1), userParty(3))
          oldParties shouldBe empty
        }
      }

      "release a party once it is removed from the configuration, keeping detected ones" in {
        for {
          store <- mkStore()
          _ <- store.addPartiesAt(Seq(userParty(3)), atSeconds(0))
          _ <- store.syncWithConfig(Set(userParty(1)))
          _ <- store.syncWithConfig(Set.empty)
          parties <- store.listPartiesAt(atSeconds(0))
        } yield parties shouldBe Seq(userParty(3))
      }

      "not ignore a configured party that is also protected" in {
        for {
          store <- mkStore(protectedParties = Set(userParty(1)))
          _ <- loggerFactory.assertLogs(
            store.syncWithConfig(Set(userParty(1))),
            _.warningMessage should include("Configured ignored parties are protected"),
          )
          parties <- store.listPartiesAt(atSeconds(0))
        } yield parties shouldBe empty
      }

      "release a protected party that was previously configured" in {
        for {
          store <- mkStore()
          _ <- store.syncWithConfig(Set(userParty(1)))
          protectedStore <- mkStore(protectedParties = Set(userParty(1)))
          _ <- loggerFactory.assertLogs(
            protectedStore.syncWithConfig(Set(userParty(1))),
            _.warningMessage should include("Configured ignored parties are protected"),
          )
          parties <- protectedStore.listPartiesAt(atSeconds(0))
        } yield parties shouldBe empty
      }
    }

    "syncConfiguredParties" should {

      "ignore configured parties permanently" in {
        for {
          store <- mkStore()
          _ <- store.syncConfiguredPartiesAt(Seq(userParty(1)), atSeconds(0))
          later <- store.listPartiesAt(atSeconds(3600L * 24 * 365))
        } yield later should contain(userParty(1))
      }

      "upgrade parties that are in backoff" in {
        for {
          store <- mkStore()
          _ <- store.addPartiesAt(Seq(userParty(1)), atSeconds(0)) // expires at 1s
          _ <- store.syncConfiguredPartiesAt(Seq(userParty(1)), atSeconds(2))
          later <- store.listPartiesAt(atSeconds(3600L * 24 * 365))
        } yield later should contain(userParty(1))
      }

      "release permanently ignored parties that are no longer configured, keeping backoff entries" in {
        for {
          store <- mkStore()
          _ <- store.syncConfiguredPartiesAt(Seq(userParty(1), userParty(2)), atSeconds(0))
          _ <- store.addPartiesAt(Seq(userParty(3)), atSeconds(0))
          _ <- store.syncConfiguredPartiesAt(Seq(userParty(2)), atSeconds(0))
          parties <- store.listPartiesAt(atSeconds(0))
          _ <- store.syncConfiguredPartiesAt(Seq.empty, atSeconds(0))
          afterEmpty <- store.listPartiesAt(atSeconds(0))
        } yield {
          parties should contain theSameElementsAs Seq(userParty(2), userParty(3))
          afterEmpty should contain theSameElementsAs Seq(userParty(3))
        }
      }

      "not be shortened or doubled by addParties" in {
        for {
          store <- mkStore()
          _ <- store.syncConfiguredPartiesAt(Seq(userParty(1)), atSeconds(0))
          _ <- store.addPartiesAt(Seq(userParty(1)), atSeconds(10))
          later <- store.listPartiesAt(atSeconds(3600L * 24 * 365))
        } yield later should contain(userParty(1))
      }

      "not be removed by removeParties" in {
        for {
          store <- mkStore()
          _ <- store.syncConfiguredPartiesAt(Seq(userParty(1)), atSeconds(0))
          removed <- store.removeParties(Seq(userParty(1)))
          parties <- store.listPartiesAt(atSeconds(0))
        } yield {
          removed shouldBe empty
          parties shouldBe Seq(userParty(1))
        }
      }

      "not rewrite rows that are already permanent" in {
        val permanentSeconds = Long.MaxValue.nanos.toMicros / oneSecond
        for {
          store <- mkStore()
          _ <- store.syncConfiguredPartiesAt(Seq(userParty(1)), atSeconds(0))
          _ <- store.syncConfiguredPartiesAt(Seq(userParty(1)), atSeconds(10))
          // a rewrite at 10s would extend the window to permanentSeconds + 10s
          afterOriginalExpiry <- store.listPartiesAt(atSeconds(permanentSeconds + 5))
        } yield afterOriginalExpiry shouldBe empty
      }

      "handle duplicate parties" in {
        for {
          store <- mkStore()
          _ <- store.syncConfiguredPartiesAt(Seq(userParty(1), userParty(1)), atSeconds(0))
          parties <- store.listPartiesAt(atSeconds(0))
        } yield parties shouldBe Seq(userParty(1))
      }

      "only affect its own store" in {
        for {
          store <- mkStore()
          otherStore <- mkStore(storeDescriptor2)
          _ <- otherStore.syncConfiguredPartiesAt(Seq(userParty(2)), atSeconds(0))
          _ <- store.syncConfiguredPartiesAt(Seq(userParty(1)), atSeconds(0))
          _ <- store.syncConfiguredPartiesAt(Seq.empty, atSeconds(0))
          own <- store.listPartiesAt(atSeconds(0))
          other <- otherStore.listPartiesAt(atSeconds(0))
        } yield {
          own shouldBe empty
          other shouldBe Seq(userParty(2))
        }
      }
    }

    "removeOldStores" should {

      "only remove the entries of old versions of this store" in {
        val unrelatedDescriptor =
          storeDescriptor.copy(participant = mkParticipantId("unrelated-participant"))
        for {
          store <- mkStore()
          oldStore <- mkStore(storeDescriptor2)
          unrelatedStore <- mkStore(unrelatedDescriptor)
          _ <- store.addPartiesAt(Seq(userParty(1)), atSeconds(0))
          _ <- oldStore.addPartiesAt(Seq(userParty(2)), atSeconds(0))
          _ <- unrelatedStore.addPartiesAt(Seq(userParty(3)), atSeconds(0))
          removed <- store.removeOldStores()
          own <- store.listPartiesAt(atSeconds(0))
          old <- oldStore.listPartiesAt(atSeconds(0))
          unrelated <- unrelatedStore.listPartiesAt(atSeconds(0))
        } yield {
          removed shouldBe 1
          own should contain(userParty(1))
          old shouldBe empty
          unrelated should contain(userParty(3))
        }
      }
    }

    "addParties" should {

      "be a no-op for an empty sequence" in {
        for {
          store <- mkStore()
          _ <- store.addPartiesAt(Seq.empty, atSeconds(0))
          parties <- store.listPartiesAt(atSeconds(0))
        } yield parties shouldBe empty
      }

      "ignores new parties for the base duration" in {
        for {
          store <- mkStore()
          _ <- store.addPartiesAt(Seq(userParty(1), userParty(2)), atSeconds(0))
          justBefore <- store.listPartiesAt(atSeconds(1) - 1)
          atExpiry <- store.listPartiesAt(atSeconds(1))
        } yield {
          justBefore should contain theSameElementsAs Seq(userParty(1), userParty(2))
          atExpiry shouldBe empty
        }
      }

      "spread the ignore duration of new parties by the configured jitter" in {
        val parties = (1 to 100).map(userParty)
        for {
          store <- DbUnavailablePartiesStore(
            storeDescriptor.copy(version = 3),
            storage,
            baseDuration,
            NonNegativeFiniteDuration(1.hour),
            wallClock,
            Set.empty,
            loggerFactory,
            baseJitter = NonNegativeFiniteDuration(10.seconds),
          )
          _ <- store.addPartiesAt(parties, atSeconds(0))
          beforeBase <- store.listPartiesAt(atSeconds(1) - 1)
          midWindow <- store.listPartiesAt(atSeconds(6))
          afterMax <- store.listPartiesAt(atSeconds(11))
        } yield {
          // every party is ignored for at least the base duration and less than base + jitter
          beforeBase should contain theSameElementsAs parties
          afterMax shouldBe empty
          // with 100 uniform samples in [1s, 11s) the durations are not all on one side of 6s
          midWindow should not be empty
          midWindow.size should be < parties.size
        }
      }

      "cap the jittered ignore duration of new parties at the maximum" in {
        val parties = (1 to 50).map(userParty)
        for {
          store <- DbUnavailablePartiesStore(
            storeDescriptor.copy(version = 4),
            storage,
            baseDuration,
            maxIgnoreDuration,
            wallClock,
            Set.empty,
            loggerFactory,
            baseJitter = NonNegativeFiniteDuration(1.hour),
          )
          _ <- store.addPartiesAt(parties, atSeconds(0))
          beforeMax <- store.listPartiesAt(atSeconds(4) - 1)
          afterMax <- store.listPartiesAt(atSeconds(4))
        } yield {
          beforeMax.size should be > 0
          afterMax shouldBe empty
        }
      }

      "double the ignore duration when a party is re-added later" in {
        for {
          store <- mkStore()
          _ <- store.addPartiesAt(Seq(userParty(1)), atSeconds(0)) // expires at 1s
          _ <- store.addPartiesAt(
            Seq(userParty(1)),
            atSeconds(1),
          ) // should bump ignore duration to 2s => expires at 3s
          justBefore <- store.listPartiesAt(atSeconds(3) - 1)
          atExpiry <- store.listPartiesAt(atSeconds(3))
        } yield {
          justBefore should contain(userParty(1))
          atExpiry shouldBe empty
        }
      }

      "not double the ignore duration when a party is re-added within its window" in {
        val midWindow = atSeconds(1) / 2
        for {
          store <- mkStore()
          _ <- store.addPartiesAt(Seq(userParty(1)), atSeconds(0)) // expires at 1s
          _ <- store.addPartiesAt(Seq(userParty(1)), midWindow) // already ignored => no-op
          justBefore <- store.listPartiesAt(atSeconds(1) - 1)
          atExpiry <- store.listPartiesAt(atSeconds(1))
        } yield {
          justBefore should contain(userParty(1))
          atExpiry shouldBe empty
        }
      }

      "cap the ignore duration at maxIgnoreDuration" in {
        for {
          store <- mkStore()
          // 0s => 1s, 1s => 2s, 3s => 4s, 7s => 4s (capped), 11s => 4s (capped) => expires at 15s
          _ <- MonadUtil.sequentialTraverse(Seq(0L, 1L, 3L, 7L, 11L))(n =>
            store.addPartiesAt(Seq(userParty(1)), atSeconds(n))
          )
          justBefore <- store.listPartiesAt(atSeconds(15) - 1)
          atExpiry <- store.listPartiesAt(atSeconds(15))
        } yield {
          justBefore should contain(userParty(1))
          atExpiry shouldBe empty
        }
      }

      "is idempotent when replayed with the same timestamp" in {
        for {
          store <- mkStore()
          // DbStorage.update may retry the statement, which must not double the duration:
          // the expiry must stay at 1s, not move to 2s
          _ <- store.addPartiesAt(Seq(userParty(1)), atSeconds(0))
          _ <- store.addPartiesAt(Seq(userParty(1)), atSeconds(0))
          justBefore <- store.listPartiesAt(atSeconds(1) - 1)
          atExpiry <- store.listPartiesAt(atSeconds(1))
        } yield {
          justBefore should contain(userParty(1))
          atExpiry shouldBe empty
        }
      }

      "restart the expiry window from the latest marking" in {
        for {
          store <- mkStore()
          _ <- store.addPartiesAt(Seq(userParty(1)), atSeconds(0)) // 1s => expires at 1s
          _ <- store.addPartiesAt(Seq(userParty(1)), atSeconds(2)) // 2s from 2s => expires at 4s
          atOldExpiry <- store.listPartiesAt(atSeconds(1))
          justBefore <- store.listPartiesAt(atSeconds(4) - 1)
          atExpiry <- store.listPartiesAt(atSeconds(4))
        } yield {
          atOldExpiry should contain(userParty(1))
          justBefore should contain(userParty(1))
          atExpiry shouldBe empty
        }
      }

      "deduplicate parties within a single call" in {
        for {
          store <- mkStore()
          _ <- store.addPartiesAt(Seq(userParty(1), userParty(1)), atSeconds(0))
          justBefore <- store.listPartiesAt(atSeconds(1) - 1)
          atExpiry <- store.listPartiesAt(atSeconds(1))
        } yield {
          justBefore should contain(userParty(1))
          atExpiry shouldBe empty
        }
      }

      "apply the insert and the doubling branch independently within one call" in {
        for {
          store <- mkStore()
          _ <- store.addPartiesAt(Seq(userParty(1)), atSeconds(0)) // expires at 1s
          // party 1's window has just elapsed => doubles to 2s => expires at 3s
          // party 2 is new => base duration => expires at 2s
          _ <- store.addPartiesAt(Seq(userParty(1), userParty(2)), atSeconds(1))
          beforeParty2Expiry <- store.listPartiesAt(atSeconds(2) - 1)
          atParty2Expiry <- store.listPartiesAt(atSeconds(2))
          atParty1Expiry <- store.listPartiesAt(atSeconds(3))
        } yield {
          beforeParty2Expiry should contain theSameElementsAs Seq(userParty(1), userParty(2))
          atParty2Expiry should contain theSameElementsAs Seq(userParty(1))
          atParty1Expiry shouldBe empty
        }
      }

      "keep the later expiry when a marking arrives out of order" in {
        for {
          store <- mkStore()
          _ <- store.addPartiesAt(Seq(userParty(1)), atSeconds(2)) // 1s => expires at 3s
          // had the stale marking landed, updated_at would rewind to 0s and the duration
          // would double to 2s, expiring at 2s instead
          _ <- store.addPartiesAt(Seq(userParty(1)), atSeconds(0))
          atRewoundExpiry <- store.listPartiesAt(atSeconds(2))
          atExpiry <- store.listPartiesAt(atSeconds(3))
        } yield {
          atRewoundExpiry should contain(userParty(1))
          atExpiry shouldBe empty
        }
      }

    }

    "removeParties" should {

      "remove only the given parties" in {
        for {
          store <- mkStore()
          _ <- store.addPartiesAt(Seq(userParty(1), userParty(2), userParty(3)), atSeconds(0))
          deleted <- store.removeParties(Seq(userParty(1), userParty(3)))
          parties <- store.listPartiesAt(atSeconds(0))
        } yield {
          deleted should contain theSameElementsAs Seq(userParty(1), userParty(3))
          parties should contain theSameElementsAs Seq(userParty(2))
        }
      }

      "be a no-op for unknown parties" in {
        for {
          store <- mkStore()
          _ <- store.addPartiesAt(Seq(userParty(1)), atSeconds(0))
          deleted <- store.removeParties(Seq(userParty(99)))
          parties <- store.listPartiesAt(atSeconds(0))
        } yield {
          deleted shouldBe empty
          parties should contain(userParty(1))
        }
      }

      "be a no-op for an empty sequence" in {
        for {
          store <- mkStore()
          _ <- store.addPartiesAt(Seq(userParty(1)), atSeconds(0))
          deleted <- store.removeParties(Seq.empty)
          parties <- store.listPartiesAt(atSeconds(0))
        } yield {
          deleted shouldBe empty
          parties should contain(userParty(1))
        }
      }

      "only return the parties that were actually removed" in {
        for {
          store <- mkStore()
          _ <- store.addPartiesAt(Seq(userParty(1)), atSeconds(0))
          deleted <- store.removeParties(Seq(userParty(1), userParty(99)))
        } yield deleted should contain theSameElementsAs Seq(userParty(1))
      }

      "return parties whose ignore window has already elapsed" in {
        for {
          store <- mkStore()
          _ <- store.addPartiesAt(Seq(userParty(1)), atSeconds(0)) // expires at 1s
          // the entry is no longer listed, but is still present and must be removable,
          // since that is what resets the backoff
          stillListed <- store.listPartiesAt(atSeconds(1))
          deleted <- store.removeParties(Seq(userParty(1)))
        } yield {
          stillListed shouldBe empty
          deleted should contain theSameElementsAs Seq(userParty(1))
        }
      }

      "reset the backoff, so a re-added party starts from the base duration again" in {
        for {
          store <- mkStore()
          _ <- store.addPartiesAt(Seq(userParty(1)), atSeconds(0)) // 1s => expires at 1s
          _ <- store.addPartiesAt(Seq(userParty(1)), atSeconds(1)) // 2s => expires at 3s
          deleted <- store.removeParties(Seq(userParty(1)))
          afterRemoval <- store.listPartiesAt(atSeconds(1))
          _ <- store.addPartiesAt(Seq(userParty(1)), atSeconds(3))
          justBefore <- store.listPartiesAt(atSeconds(4) - 1)
          atExpiry <- store.listPartiesAt(atSeconds(4))
        } yield {
          deleted should contain theSameElementsAs Seq(userParty(1))
          afterRemoval shouldBe empty
          justBefore should contain(userParty(1))
          atExpiry shouldBe empty
        }
      }

      "not delete parties from other stores" in {
        for {
          store1 <- mkStore(storeDescriptor)
          store2 <- mkStore(storeDescriptor2)
          _ <- store1.addPartiesAt(Seq(userParty(1)), atSeconds(0))
          _ <- store2.addPartiesAt(Seq(userParty(1)), atSeconds(0))
          deleted <- store1.removeParties(Seq(userParty(1)))
          parties1 <- store1.listPartiesAt(atSeconds(0))
          parties2 <- store2.listPartiesAt(atSeconds(0))
        } yield {
          deleted should contain theSameElementsAs Seq(userParty(1))
          parties1 shouldBe empty
          parties2 should contain theSameElementsAs Seq(userParty(1))
        }
      }
    }

    "listParties" should {

      "only return entries whose ignore window has not elapsed" in {
        for {
          store <- mkStore()
          _ <- store.addPartiesAt(Seq(userParty(1)), atSeconds(0)) // expires at 1s
          _ <- store.addPartiesAt(Seq(userParty(2)), atSeconds(1)) // expires at 2s
          parties <- store.listPartiesAt(atSeconds(1))
        } yield {
          parties should contain theSameElementsAs Seq(userParty(2))
        }
      }

      "not return parties from other stores" in {
        for {
          store1 <- mkStore(storeDescriptor)
          store2 <- mkStore(storeDescriptor2)
          _ <- store1.addPartiesAt(Seq(userParty(1)), atSeconds(0))
          parties1 <- store1.listPartiesAt(atSeconds(0))
          parties2 <- store2.listPartiesAt(atSeconds(0))
        } yield {
          parties1 should contain theSameElementsAs Seq(userParty(1))
          parties2 shouldBe empty
        }
      }
    }

    "userVersion" should {

      "start with an empty store when the userVersion is bumped, and keep the old data" in {
        val bumped = storeDescriptor.copy(userVersion = Some(1L))
        for {
          oldStore <- mkStore(storeDescriptor)
          _ <- oldStore.addPartiesAt(Seq(userParty(1), userParty(2)), atSeconds(0))
          newStore <- mkStore(bumped)
          newParties <- newStore.listPartiesAt(atSeconds(0))
          oldParties <- oldStore.listPartiesAt(atSeconds(0))
        } yield {
          newStore.storeId should not be oldStore.storeId
          newParties shouldBe empty
          oldParties should contain theSameElementsAs Seq(userParty(1), userParty(2))
        }
      }

      "resolve to the same store for the same userVersion" in {
        val bumped = storeDescriptor.copy(userVersion = Some(1L))
        for {
          store1 <- mkStore(bumped)
          _ <- store1.addPartiesAt(Seq(userParty(1)), atSeconds(0))
          store2 <- mkStore(bumped)
          parties <- store2.listPartiesAt(atSeconds(0))
        } yield {
          store2.storeId shouldBe store1.storeId
          parties should contain theSameElementsAs Seq(userParty(1))
        }
      }
    }
  }

  override protected def cleanDb(
      storage: DbStorage
  )(implicit traceContext: TraceContext): FutureUnlessShutdown[?] =
    resetAllAppTables(storage)
}
