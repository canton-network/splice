// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.validator.admin.http

import com.digitalasset.canton.BaseTest
import com.digitalasset.canton.topology.{PartyId, SynchronizerId}
import com.digitalasset.canton.tracing.TraceContext
import com.google.protobuf.ByteString
import io.circe.Json
import io.circe.syntax.*
import org.apache.pekko.stream.Materializer
import org.lfdecentralizedtrust.splice.auth.AuthenticationOnlyAuthExtractor.AuthenticatedRequest
import org.lfdecentralizedtrust.splice.codegen.java.splice.amulet.svrightsowner.{
  SvNodeAssignment,
  SvRightsOwner,
  SvRightsOwnerInfo,
}
import org.lfdecentralizedtrust.splice.http.v0.definitions
import org.lfdecentralizedtrust.splice.http.v0.scanproxy.ScanproxyResource
import org.lfdecentralizedtrust.splice.scan.admin.api.client.BftScanConnection
import org.lfdecentralizedtrust.splice.store.MultiDomainAcsStore.ContractState
import org.lfdecentralizedtrust.splice.util.{Contract, ContractWithState}
import org.scalatest.wordspec.AnyWordSpec

import java.time.Instant
import scala.concurrent.{ExecutionContext, Future}

class HttpScanProxyHandlerTest extends AnyWordSpec with BaseTest {
  private val party = PartyId.tryFromProtoPrimitive("owner::dummy")

  private def lookup(owners: Vector[ContractWithState[SvRightsOwner.ContractId, SvRightsOwner]]) = {
    val scan = mock[BftScanConnection]
    when(scan.listSvRightsOwnersByParty(eqTo(party))(any[ExecutionContext], any[TraceContext]))
      .thenReturn(Future.successful(owners))
    new HttpScanProxyHandler(scan, loggerFactory)(
      ExecutionContext.global,
      mock[Materializer],
      tracer,
    ).listSvRightsOwnersByParty(ScanproxyResource.ListSvRightsOwnersByPartyResponse)(
      party.toProtoPrimitive
    )(AuthenticatedRequest("user", TraceContext.empty))
      .futureValue
  }

  "SV rights owner lookup" should {
    "forward matching contracts with their disclosure data" in {
      val domainId = "synchronizer::dummy"
      val createdAt = "2026-01-01T00:00:00Z"
      val templateId = SvRightsOwner.TEMPLATE_ID_WITH_PACKAGE_ID
      val owner = ContractWithState(
        contract = Contract[SvRightsOwner.ContractId, SvRightsOwner](
          identifier = templateId,
          contractId = new SvRightsOwner.ContractId("contract-id"),
          payload = new SvRightsOwner(
            "dso::dummy",
            "owner",
            new SvRightsOwnerInfo(
              party.toProtoPrimitive,
              java.util.Map.of[String, SvNodeAssignment](),
            ),
          ),
          createdEventBlob = ByteString.copyFromUtf8("blob"),
          createdAt = Instant.parse(createdAt),
        ),
        state = ContractState.Assigned(SynchronizerId.tryFromString(domainId)),
      )

      lookup(Vector(owner)) match {
        case ScanproxyResource.ListSvRightsOwnersByPartyResponseOK(response) =>
          response.svRightsOwners.map(_.domainId) shouldBe Vector(Some(domainId))
          response.svRightsOwners.map(_.contract.contractId) shouldBe Vector("contract-id")
          response.svRightsOwners.map(_.contract.templateId) shouldBe Vector(
            s"${templateId.getPackageId}:${templateId.getModuleName}:${templateId.getEntityName}"
          )
          response.svRightsOwners.map(_.contract.payload.hcursor.get[String]("name")) shouldBe
            Vector(Right("owner"))
          response.svRightsOwners.map(_.contract.createdEventBlob) shouldBe Vector("YmxvYg==")
          response.svRightsOwners.map(_.contract.createdAt) shouldBe Vector(createdAt)
          response.asJson shouldBe Json.obj("sv_rights_owners" -> response.svRightsOwners.asJson)
      }
    }

    "return 200 with an empty list when no contracts match" in {
      lookup(Vector.empty) shouldBe ScanproxyResource.ListSvRightsOwnersByPartyResponse.OK(
        definitions.ListSvRightsOwnersByPartyResponse(Vector.empty)
      )
    }
  }
}
