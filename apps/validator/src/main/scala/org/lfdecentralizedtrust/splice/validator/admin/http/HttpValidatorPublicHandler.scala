// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.validator.admin.http

import org.lfdecentralizedtrust.splice.http.v0.{definitions, validator_public as v0}
import org.lfdecentralizedtrust.splice.scan.admin.api.client.BftScanConnection
import org.lfdecentralizedtrust.splice.validator.store.ValidatorStore
import com.digitalasset.canton.caching.ScaffeineCache
import com.digitalasset.canton.logging.{NamedLoggerFactory, NamedLogging}
import com.digitalasset.canton.tracing.Spanning
import com.github.blemale.scaffeine.Scaffeine
import io.opentelemetry.api.trace.Tracer
import org.apache.pekko.stream.Materializer

import scala.concurrent.{ExecutionContext, Future}
import scala.concurrent.duration.*

class HttpValidatorPublicHandler(
    store: ValidatorStore,
    scanConnection: BftScanConnection,
    validatorUserName: String,
    protected val loggerFactory: NamedLoggerFactory,
)(implicit
    ec: ExecutionContext,
    mat: Materializer,
    tracer: Tracer,
) extends v0.ValidatorPublicHandler[Unit]
    with Spanning
    with NamedLogging {
  private val workflowId = this.getClass.getSimpleName

  // Look up the right in scan, as the validator is not necessarily a stakeholder of it.
  // Cached to avoid a scan request on every call of this public endpoint.
  private val isFeaturedCache =
    ScaffeineCache.buildTracedAsync[Future, Unit, Boolean](
      Scaffeine().expireAfterWrite(1.minute),
      implicit tc =>
        _ => scanConnection.lookupFeaturedAppRight(store.key.validatorParty).map(_.isDefined),
    )(logger, "validatorIsFeatured")

  def getValidatorUserInfo(
      respond: v0.ValidatorPublicResource.GetValidatorUserInfoResponse.type
  )()(
      fake: Unit
  ): Future[v0.ValidatorPublicResource.GetValidatorUserInfoResponse] =
    withNewTrace(workflowId) { implicit tc => _ =>
      for {
        isFeatured <- isFeaturedCache.get(())
      } yield definitions.GetValidatorUserInfoResponse(
        store.key.validatorParty.filterString,
        validatorUserName,
        isFeatured,
      )
    }
}
