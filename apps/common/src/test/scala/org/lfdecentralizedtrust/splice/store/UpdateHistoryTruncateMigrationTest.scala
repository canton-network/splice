// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.store

import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.topology.{PartyId, SynchronizerId}
import slick.jdbc.canton.ActionBasedSQLInterpolation.Implicits.actionBasedSQLInterpolationCanton

import scala.concurrent.Future

/** Tests the data migration `V092__truncate_validator_history.sql`.
  *
  * script is loaded from the classpath and
  * run by hand against the already fully migrated schema of the test database. The data is
  * written with the real ingestion code of [[UpdateHistory]], under the store names that the apps
  * of Splice use, and is spread over both generations of the big tables (the `_legacy` tables
  * and the partitioned tables). The incremental ACS snapshot tables of V060 are filled
  * as well.
  *
  * The migration must only truncate when every history belongs to the validator app. Truncating
  * cannot be undone, so the tests for the other apps are the important ones.
  */

class UpdateHistoryTruncateMigrationTest extends UpdateHistoryTestBase {

  // The store names under which the validator app wrote update history before it stopped doing so in #5523.
  private val validatorStoreName = "DbValidatorStore"
  private val userWalletStoreName = "DbUserWalletStore"
  private val externalPartyWalletStoreName = "DbExternalPartyWalletStore"

  // The store names of the other apps that share the same db schema. Their update history must
  // never be truncated. Today only the Scan app still ingests update history, the others did
  // before V051 and are listed to make sure that none of them passes the predicate.
  private val otherAppStoreNames = Seq(
    "DbScanStore",
    "DbSvDsoStore",
    "DbSvSvStore",
    "DbSplitwellStore",
  )

  // Every table that the migration truncates: the update history tables (both the legacy tables
  // and the partitioned ones of V085) and the tables that reference them.
  private val truncatedTables = Seq(
    "update_history_descriptors",
    "update_history_last_ingested_offsets",
    "update_history_backfilling",
    "update_history_transactions",
    "update_history_creates",
    "update_history_exercises",
    "update_history_assignments",
    "update_history_unassignments",
    "update_history_transactions_legacy",
    "update_history_creates_legacy",
    "update_history_exercises_legacy",
    "update_history_assignments_legacy",
    "update_history_unassignments_legacy",
    "acs_incremental_snapshot",
    "acs_incremental_snapshot_data_next",
    "acs_incremental_snapshot_data_next_v2",
  )

  "V092__truncate_validator_history" should {

    "truncate all tables if there are only validator app histories" in {
      for {
        validatorHistory <- ingestHistory(validatorStoreName, partyIndex = 1)
        _ <- ingestHistory(userWalletStoreName, partyIndex = 2)
        _ <- ingestHistory(userWalletStoreName, partyIndex = 3)
        _ <- ingestHistory(externalPartyWalletStoreName, partyIndex = 4)
        _ <- ingestIncrementalAcsSnapshot(validatorHistory)
        before <- rowCounts()
        _ <- runMigration()
        after <- rowCounts()
      } yield {
        withClue("all 16 tables are populated before the migration") {
          before.collect { case (table, 0) => table } shouldBe empty
        }
        withClue("all tables are truncated by the migration: ") {
          after.filter { case (_, count) => count != 0 } shouldBe empty
        }
      }
    }

    otherAppStoreNames.foreach { storeName =>
      s"leave all tables untouched if a $storeName history is present" in {
        for {
          validatorHistory <- ingestHistory(validatorStoreName, partyIndex = 1)
          _ <- ingestHistory(userWalletStoreName, partyIndex = 2)
          _ <- ingestHistory(storeName, partyIndex = 3)
          _ <- ingestIncrementalAcsSnapshot(validatorHistory)
          before <- rowCounts()
          _ <- runMigration()
          after <- rowCounts()
        } yield {
          withClue("all 16 tables are populated before the migration: ") {
            before.collect { case (table, 0) => table } shouldBe empty
          }
          withClue("no table is changed by the migration: ") {
            after shouldBe before
          }
        }
      }
    }

    "leave all tables untouched if the store name of a history is null" in {
      for {
        validatorHistory <- ingestHistory(validatorStoreName, partyIndex = 1)
        userHistory <- ingestHistory(userWalletStoreName, partyIndex = 2)
        _ <- clearStoreName(userHistory)
        _ <- ingestIncrementalAcsSnapshot(validatorHistory)
        before <- rowCounts()
        _ <- runMigration()
        after <- rowCounts()
      } yield {
        withClue("all 16 tables are populated before the migration: ") {
          before.collect { case (table, 0) => table } shouldBe empty
        }
        withClue("no table is changed by the migration: ") {
          after shouldBe before
        }
      }
    }

    "succeed if there is no update history at all" in {
      for {
        _ <- runMigration()
        after <- rowCounts()
      } yield {
        withClue("all tables are empty after the migration: ") {
          after.filter { case (_, count) => count != 0 } shouldBe empty
        }
      }
    }
  }

  /** Creates a history with the given store name for a new party, and ingests the lifecycle of two
    * contracts into it. The first one is moved to the legacy tables, so that every update history
    * table has rows in both of its generations. The backfilling state is initialized as well.
    */
  private def ingestHistory(storeName: String, partyIndex: Int): Future[UpdateHistory] = {
    val party = userParty(partyIndex)
    val store = mkStore(updateStreamParty = party, storeName = storeName)
    for {
      _ <- initStore(store)
      _ <- store.initializeBackfilling(migration1, domain1, "joining-update", complete = false)
      _ <- ingestContractLifecycle(store, party, contractIndex = 0)
      _ <- ingestContractLifecycle(store, party, contractIndex = 1)
      _ <- moveToLegacyTables(store.historyId, time(5))
    } yield store
  }

  /** Ingests the updates of a contract that is created, moved to another synchronizer and back,
    * and then archived, which fills the transactions, creates, exercises, assignments and
    * unassignments. Its updates have the consecutive offsets and record times that follow those
    * of the contract before it.
    */
  private def ingestContractLifecycle(
      store: UpdateHistory,
      party: PartyId,
      contractIndex: Int,
  ): Future[Unit] = {
    val contractId = validContractId(contractIndex + 1)
    val reassignmentId = "%08d".format(contractIndex + 1)
    val first = 4 * contractIndex
    for {
      _ <- create(domain1, contractId, validOffset(first + 1), party, store, time(first + 1))
      _ <- unassign(
        domain1,
        domain2,
        contractId,
        validOffset(first + 2),
        party,
        1,
        reassignmentId,
        store,
        time(first + 2),
      )
      _ <- assign(
        domain2,
        domain1,
        contractId,
        validOffset(first + 3),
        party,
        1,
        reassignmentId,
        store,
        time(first + 3),
      )
      _ <- archive(domain2, contractId, validOffset(first + 4), party, store, time(first + 4))
    } yield ()
  }

  // `DomainSyntax.archive` ingests an archived event, which does not get an exercise in the
  // update history. This ingests the consuming exercise of the Archive choice.
  private def archive(
      domain: SynchronizerId,
      contractId: String,
      offset: Long,
      party: PartyId,
      store: UpdateHistory,
      recordTime: CantonTimestamp,
  ) = {
    val unit = com.daml.ledger.javaapi.data.Unit.getInstance()
    domain.exercise(
      appRewardCoupon(0, party, contractId = contractId),
      None,
      "Archive",
      unit,
      unit,
      offset,
      recordTime.toInstant,
      recordTime.toInstant,
    )(store)
  }

  /** Fills the tables of the incremental ACS snapshots, which reference the history.
    */
  private def ingestIncrementalAcsSnapshot(history: UpdateHistory): Future[Unit] =
    for {
      _ <- storage.underlying
        .queryAndUpdate(
          sqlu"""
            insert into acs_incremental_snapshot
              (history_id, table_name, record_time, migration_id, target_record_time)
            values (${history.historyId}, 'test_table', 1, 1, 1)""".map(_ => ()),
          "test.insertIncrementalSnapshot",
        )
        .failOnShutdown
      _ <- storage.underlying
        .queryAndUpdate(
          sqlu"""
            insert into acs_incremental_snapshot_data_next
              (snapshot_id, create_id, contract_id, created_at, unlocked_amulet_balance,
               locked_amulet_balance, template_id, stakeholders)
            select snapshot_id, 1, 'cid', 1, 0, 0, 'template', array['stakeholder']
            from acs_incremental_snapshot
            where history_id = ${history.historyId}""".map(_ => ()),
          "test.insertIncrementalSnapshotData",
        )
        .failOnShutdown
      _ <- storage.underlying
        .queryAndUpdate(
          sqlu"""
            insert into acs_incremental_snapshot_data_next_v2
              (snapshot_id, contract_id, create_arguments, event_id, record_time,
               template_id_package_id, package_name, template_id_module_name,
               template_id_entity_name, created_at, signatories, observers)
            select snapshot_id, 'cid', to_jsonb(1), 'event', 1, 'package', 'package-name',
                   'Module', 'Entity', 1, array['signatory'], array[]::text[]
            from acs_incremental_snapshot
            where history_id = ${history.historyId}""".map(_ => ()),
          "test.insertIncrementalSnapshotDataV2",
        )
        .failOnShutdown
    } yield ()

  private def clearStoreName(history: UpdateHistory): Future[Unit] =
    storage.underlying
      .queryAndUpdate(
        sqlu"""
          update update_history_descriptors
          set store_name = null
          where id = ${history.historyId}""".map(_ => ()),
        "test.clearStoreName",
      )
      .failOnShutdown

  private def countRows(table: String): Future[Int] =
    storage
      .query(sql"select count(*) from #$table".as[Int].head, s"test.countRows.$table")
      .failOnShutdown

  private def rowCounts(): Future[Map[String, Int]] =
    Future
      .traverse(truncatedTables)(table => countRows(table).map(table -> _))
      .map(_.toMap)

  /** Runs the migration script as is, like Flyway does when it migrates a database that already
    * has data.
    */
  private def runMigration(): Future[Unit] = {
    val script = scala.util.Using.resource(
      scala.io.Source.fromResource(
        "db/migration/canton-network/postgres/stable/V092__truncate_validator_history.sql"
      )
    )(_.mkString)
    storage.underlying
      .queryAndUpdate(sqlu"#$script".map(_ => ()), "test.runTruncateValidatorHistoryMigration")
      .failOnShutdown
  }
}
