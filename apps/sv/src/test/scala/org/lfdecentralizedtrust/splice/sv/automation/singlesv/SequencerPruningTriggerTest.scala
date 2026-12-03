// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.sv.automation.singlesv

import com.digitalasset.canton.BaseTest
import com.digitalasset.canton.data.CantonTimestamp
import org.scalatest.wordspec.AnyWordSpec

class SequencerPruningTriggerTest extends AnyWordSpec with BaseTest {

  private val startedAt = CantonTimestamp.Epoch
  private val gracePeriod = SequencerPruningTrigger.latestRecordTimeGracePeriod

  "SequencerPruningTrigger.latestRecordTimeOverdue" should {
    "be false until the grace period after the start has passed" in {
      SequencerPruningTrigger.latestRecordTimeOverdue(startedAt, startedAt) shouldBe false
      SequencerPruningTrigger.latestRecordTimeOverdue(
        startedAt,
        startedAt.plus(gracePeriod),
      ) shouldBe false
    }

    "be true after the grace period" in {
      SequencerPruningTrigger.latestRecordTimeOverdue(
        startedAt,
        startedAt.plus(gracePeriod).plusSeconds(1),
      ) shouldBe true
    }
  }
}
