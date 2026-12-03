// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.sv.automation.singlesv

import com.digitalasset.canton.BaseTest
import com.digitalasset.canton.data.CantonTimestamp
import org.scalatest.wordspec.AnyWordSpec

class SequencerPruningTriggerTest extends AnyWordSpec with BaseTest {

  private val startedAt = CantonTimestamp.Epoch
  private val gracePeriod = SequencerPruningTrigger.startupGracePeriod

  "SequencerPruningTrigger.unprunedSpanHours" should {
    "be the hours between the earliest unpruned and the latest record time" in {
      SequencerPruningTrigger.unprunedSpanHours(
        Some(startedAt),
        Some(startedAt.plus(java.time.Duration.ofHours(36)).plusSeconds(59)),
      ) shouldBe Some(36L)
    }

    "be unknown while one of the record times is unknown" in {
      SequencerPruningTrigger.unprunedSpanHours(None, Some(startedAt)) shouldBe None
      SequencerPruningTrigger.unprunedSpanHours(Some(startedAt), None) shouldBe None
    }
  }

  "SequencerPruningTrigger.startupGracePeriodIsOver" should {
    "be false until the grace period after the start has passed" in {
      SequencerPruningTrigger.startupGracePeriodIsOver(startedAt, startedAt) shouldBe false
      SequencerPruningTrigger.startupGracePeriodIsOver(
        startedAt,
        startedAt.plus(gracePeriod),
      ) shouldBe false
    }

    "be true after the grace period" in {
      SequencerPruningTrigger.startupGracePeriodIsOver(
        startedAt,
        startedAt.plus(gracePeriod).plusSeconds(1),
      ) shouldBe true
    }
  }
}
