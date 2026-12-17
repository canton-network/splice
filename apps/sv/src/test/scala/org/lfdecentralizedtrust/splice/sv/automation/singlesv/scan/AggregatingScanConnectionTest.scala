// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.sv.automation.singlesv.scan

import com.daml.metrics.api.noop.NoOpMetricsFactory
import com.digitalasset.canton.concurrent.FutureSupervisor
import com.digitalasset.canton.tracing.TraceContext
import com.digitalasset.canton.{BaseTest, HasExecutionContext}
import io.grpc.{Status, StatusRuntimeException}
import org.apache.pekko.stream.Materializer
import org.lfdecentralizedtrust.splice.config.UpgradesConfig
import org.lfdecentralizedtrust.splice.environment.RetryProvider
import org.lfdecentralizedtrust.splice.http.HttpClient
import org.lfdecentralizedtrust.splice.scan.admin.api.client.SingleScanConnection
import org.lfdecentralizedtrust.splice.sv.store.SvDsoStore
import org.lfdecentralizedtrust.splice.util.TemplateJsonDecoder
import org.scalatest.wordspec.AnyWordSpec

import scala.concurrent.{Future, Promise}

class AggregatingScanConnectionTest extends AnyWordSpec with BaseTest with HasExecutionContext {

  "AggregatingScanConnection.fromAllScans" should {

    "fail when the retry provider is closed while a scan has not answered" in {
      val retryProvider =
        RetryProvider(loggerFactory, timeouts, FutureSupervisor.Noop, NoOpMetricsFactory)
      implicit val httpClient: HttpClient = mock[HttpClient]
      implicit val mat: Materializer = mock[Materializer]
      implicit val templateJsonDecoder: TemplateJsonDecoder = mock[TemplateJsonDecoder]
      val connection = new AggregatingScanConnection(
        mock[SvDsoStore],
        UpgradesConfig(),
        wallClock,
        retryProvider,
        loggerFactory,
      ) {
        override protected def getScanUrls(includeSelf: Boolean)(implicit
            tc: TraceContext
        ): Future[Seq[String]] = Future.successful(Seq("http://localhost:5012"))
      }
      val neverAnswered = Promise[String]().future

      val result = connection.fromAllScans(includeSelf = true)((_: SingleScanConnection) =>
        neverAnswered
      )
      retryProvider.close()

      inside(result.failed.futureValue) { case e: StatusRuntimeException =>
        e.getStatus.getCode shouldBe Status.Code.UNAVAILABLE
      }
    }
  }
}
