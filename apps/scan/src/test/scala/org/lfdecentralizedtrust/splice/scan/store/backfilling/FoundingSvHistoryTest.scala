// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.store.backfilling

import com.daml.ledger.api.v2.TraceContextOuterClass
import com.daml.ledger.javaapi.data.{CreatedEvent, DamlRecord, Identifier, Party, Transaction}
import com.digitalasset.canton.BaseTest
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.topology.{PartyId, SynchronizerId}
import com.google.protobuf.ByteString
import org.lfdecentralizedtrust.splice.environment.ledger.api.TransactionTreeUpdate
import org.lfdecentralizedtrust.splice.scan.store.backfilling.FoundingSvHistory.{
  FromGenesis,
  NotFromGenesis,
  NotIngested,
  fromFirstUpdate,
}
import org.lfdecentralizedtrust.splice.store.TreeUpdateWithMigrationId
import org.lfdecentralizedtrust.splice.store.UpdateHistory.UpdateHistoryResponse
import org.scalatest.wordspec.AnyWordSpec

import java.time.Instant
import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*

class FoundingSvHistoryTest extends AnyWordSpec with BaseTest {

  private def ts(seconds: Int): CantonTimestamp = CantonTimestamp.ofEpochSecond(seconds.toLong)

  private val synchronizerId = SynchronizerId.tryFromString("synchronizer::id")
  private val dsoParty = PartyId.tryFromProtoPrimitive("dso::party")

  /** An update at `seconds` whose only event creates a contract of the template with `party` as its first field. */
  private def updateCreating(
      seconds: Int,
      moduleName: String,
      entityName: String,
      party: PartyId,
      migrationId: Long,
      signatories: Seq[PartyId],
  ): TreeUpdateWithMigrationId = {
    val created = new CreatedEvent(
      Seq.empty[String].asJava,
      0L,
      0,
      new Identifier("package-id", moduleName, entityName),
      "splice-dso-governance",
      s"contract-$seconds",
      new DamlRecord(new DamlRecord.Field("dso", new Party(party.toProtoPrimitive))),
      ByteString.EMPTY,
      Map.empty[Identifier, DamlRecord].asJava,
      Map.empty[Identifier, com.google.rpc.Status].asJava,
      None.toJava,
      signatories.map(_.toProtoPrimitive).asJava,
      Seq.empty[String].asJava,
      Instant.EPOCH,
      false,
      "package-id",
    )
    val tx = new Transaction(
      s"update-$seconds",
      "",
      "",
      Instant.EPOCH,
      Seq[com.daml.ledger.javaapi.data.Event](created).asJava,
      0L,
      synchronizerId.toProtoPrimitive,
      TraceContextOuterClass.TraceContext.getDefaultInstance,
      ts(seconds).toInstant,
      ByteString.EMPTY,
      0L,
    )
    TreeUpdateWithMigrationId(
      UpdateHistoryResponse(TransactionTreeUpdate(tx), synchronizerId),
      migrationId,
    )
  }

  private def foundingTransaction(
      seconds: Int,
      migrationId: Long,
      dso: PartyId = dsoParty,
      signatories: Option[Seq[PartyId]] = None,
  ) =
    updateCreating(
      seconds,
      "Splice.DsoBootstrap",
      "DsoBootstrap",
      dso,
      migrationId,
      signatories.getOrElse(Seq(dso)),
    )

  "FoundingSvHistory.fromFirstUpdate" should {

    "not know where an update history starts that has not ingested anything" in {
      fromFirstUpdate(None, dsoParty, None) shouldBe NotIngested
    }

    "find the founding transaction in any migration id" in {
      fromFirstUpdate(
        Some(foundingTransaction(10, migrationId = 3)),
        dsoParty,
        Some(ts(100)),
      ) shouldBe FromGenesis(3, synchronizerId, ts(10), Some(ts(100)))
    }

    "not take a later first update, e.g., after pruning, for the founding transaction" in {
      val later =
        updateCreating(50, "Splice.DsoRules", "DsoRules", dsoParty, migrationId = 0, Seq(dsoParty))
      fromFirstUpdate(Some(later), dsoParty, None) shouldBe NotFromGenesis
    }

    "not take the founding transaction of another DSO for the founding transaction" in {
      val otherDso = PartyId.tryFromProtoPrimitive("other-dso::party")
      fromFirstUpdate(
        Some(foundingTransaction(10, migrationId = 0, dso = otherDso)),
        dsoParty,
        None,
      ) shouldBe NotFromGenesis
    }

    "not take a look-alike that the DSO party did not sign for the founding transaction" in {
      val attacker = PartyId.tryFromProtoPrimitive("attacker::party")
      fromFirstUpdate(
        Some(foundingTransaction(10, migrationId = 0, signatories = Some(Seq(attacker)))),
        dsoParty,
        None,
      ) shouldBe NotFromGenesis
    }

    "take a founding transaction stored without signatories, from before they were stored" in {
      fromFirstUpdate(
        Some(foundingTransaction(10, migrationId = 0, signatories = Some(Seq.empty))),
        dsoParty,
        None,
      ) shouldBe FromGenesis(0, synchronizerId, ts(10), None)
    }
  }
}
