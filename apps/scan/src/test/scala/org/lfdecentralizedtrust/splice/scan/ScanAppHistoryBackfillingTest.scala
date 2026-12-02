// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan

import com.digitalasset.canton.BaseTest
import org.scalatest.wordspec.AnyWordSpec

import java.time.Instant

class ScanAppHistoryBackfillingTest extends AnyWordSpec with BaseTest {

  private val founded = Instant.parse("2026-01-02T10:15:00Z")

  "joinedAfterFirstDay" should {
    "be false for the founding SV" in {
      ScanApp.joinedAfterFirstDay(Some(founded), Some(founded)) shouldBe false
    }

    "be false for an SV that joined on the first day" in {
      ScanApp.joinedAfterFirstDay(
        Some(founded),
        Some(Instant.parse("2026-01-02T23:59:59Z")),
      ) shouldBe false
    }

    "be true for an SV that joined on a later day" in {
      ScanApp.joinedAfterFirstDay(
        Some(founded),
        Some(Instant.parse("2026-01-03T00:00:00Z")),
      ) shouldBe true
    }

    "be false while a hosting time is not known" in {
      ScanApp.joinedAfterFirstDay(None, Some(founded)) shouldBe false
      ScanApp.joinedAfterFirstDay(Some(founded), None) shouldBe false
    }
  }

  "historyBackfillingOffBecause" should {
    "keep backfilling for an SV of the first day without legacy update history" in {
      ScanApp.historyBackfillingOffBecause(
        hasLegacyUpdateHistory = false,
        joinedAfterFirstDay = false,
      ) shouldBe None
    }

    "turn backfilling off for an SV with legacy update history" in {
      ScanApp.historyBackfillingOffBecause(
        hasLegacyUpdateHistory = true,
        joinedAfterFirstDay = false,
      ) should not be empty
    }

    "turn backfilling off for an SV that joined after the first day" in {
      ScanApp.historyBackfillingOffBecause(
        hasLegacyUpdateHistory = false,
        joinedAfterFirstDay = true,
      ) should not be empty
    }
  }
}
