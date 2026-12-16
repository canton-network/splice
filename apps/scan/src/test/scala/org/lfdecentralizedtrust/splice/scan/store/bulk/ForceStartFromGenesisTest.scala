// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.store.bulk

import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.{BaseTest, HasExecutionContext}
import io.grpc.{Status, StatusRuntimeException}
import org.lfdecentralizedtrust.splice.scan.config.BulkStorageConfig
import org.lfdecentralizedtrust.splice.scan.store.historystart.HistoryStart
import org.scalatest.wordspec.AnyWordSpec

import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.Future

class ForceStartFromGenesisTest extends AnyWordSpec with BaseTest with HasExecutionContext {

  private val flagSet = BulkStorageConfig(debugForceStartFromGenesis = true)
  private val from =
    HistoryStart.From(CantonTimestamp.assertFromInstant(Instant.parse("2026-01-02T10:15:00Z")))

  private def check(
      config: BulkStorageConfig,
      start: Option[HistoryStart],
      analyzableTimeWindowIsUnlimited: Boolean,
  ): Future[Unit] =
    ForceStartFromGenesis.failIfRefused(
      config,
      () => Future.successful(start),
      analyzableTimeWindowIsUnlimited,
    )

  private def failure(
      start: Option[HistoryStart],
      analyzableTimeWindowIsUnlimited: Boolean,
  ): StatusRuntimeException =
    check(flagSet, start, analyzableTimeWindowIsUnlimited).failed.futureValue match {
      case e: StatusRuntimeException => e
      case other => fail(s"expected a StatusRuntimeException, got $other")
    }

  "ForceStartFromGenesis" should {

    "let the reset go ahead on a Scan whose history starts at genesis and is not pruned" in {
      check(flagSet, Some(HistoryStart.Genesis), analyzableTimeWindowIsUnlimited = true).futureValue
    }

    "fail on a Scan whose history starts after genesis" in {
      val e = failure(Some(from), analyzableTimeWindowIsUnlimited = true)
      withClue(e.getStatus.getDescription) {
        e.getStatus.getCode shouldBe Status.Code.FAILED_PRECONDITION
        e.getStatus.getDescription should include("starts at")
        e.getStatus.getDescription should include("debugForceStartFromGenesis")
      }
    }

    "fail on a Scan from genesis whose analyzable time window is limited, as it may be pruned" in {
      val e = failure(Some(HistoryStart.Genesis), analyzableTimeWindowIsUnlimited = false)
      withClue(e.getStatus.getDescription) {
        e.getStatus.getCode shouldBe Status.Code.FAILED_PRECONDITION
        e.getStatus.getDescription should include("pruned")
      }
    }

    "fail while the history start is not known" in {
      val e = failure(None, analyzableTimeWindowIsUnlimited = true)
      withClue(e.getStatus.getDescription) {
        e.getStatus.getDescription should include("not known yet")
      }
    }

    "not read the history start when the flag is not set" in {
      val reads = new AtomicInteger(0)
      ForceStartFromGenesis
        .failIfRefused(
          BulkStorageConfig(),
          () => {
            reads.incrementAndGet()
            Future.successful(Some(from))
          },
          analyzableTimeWindowIsUnlimited = false,
        )
        .futureValue
      reads.get() shouldBe 0
    }
  }
}
