// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.automation

import com.digitalasset.canton.BaseTest
import com.digitalasset.canton.data.CantonTimestamp
import org.lfdecentralizedtrust.splice.scan.automation.PruneUpdateHistoryTrigger.{prunable, startOf}
import org.scalatest.wordspec.AnyWordSpec

import java.time.LocalDate

class PruneUpdateHistoryTriggerTest extends AnyWordSpec with BaseTest {

  private val day1 = LocalDate.of(2026, 11, 1)
  private val days = (0L to 9L).map(day1.plusDays).toSet
  private val endOfDay1 = startOf(day1.plusDays(1))
  private val muchLater = startOf(day1.plusDays(30))

  "prunable" should {

    "be the oldest day committed and before the analyzable time window" in {
      forEvery(
        Table(
          (
            "case",
            "days",
            "startAtw",
            "committed",
            "updateHistoryLoaded",
            "legacyTablesExist",
            "expected",
          ),
          (
            "be nothing while bulk storage has committed no updates",
            days,
            Some(muchLater),
            CantonTimestamp.MinValue,
            true,
            false,
            None,
          ),
          (
            "be nothing with an unlimited analyzable time window",
            days,
            None,
            muchLater,
            true,
            false,
            None,
          ),
          (
            "be nothing while the first day is not fully committed to bulk storage",
            days,
            Some(muchLater),
            endOfDay1.minusSeconds(1),
            true,
            false,
            None,
          ),
          (
            "be nothing while the first day ends inside the analyzable time window",
            days,
            Some(endOfDay1.minusSeconds(1)),
            muchLater,
            true,
            false,
            None,
          ),
          (
            "be the oldest day once it is committed and before the analyzable time window",
            days,
            Some(endOfDay1),
            endOfDay1,
            true,
            false,
            Some(day1),
          ),
          (
            "be the oldest day when several days are prunable",
            days,
            Some(muchLater),
            muchLater,
            true,
            false,
            Some(day1),
          ),
          (
            "be nothing while the update history is not loaded from bulk storage",
            days,
            Some(muchLater),
            muchLater,
            false,
            false,
            None,
          ),
          (
            "be the oldest day once the update history is loaded from bulk storage",
            days,
            Some(muchLater),
            muchLater,
            true,
            false,
            Some(day1),
          ),
          (
            "be nothing while legacy update history tables exist",
            days,
            Some(muchLater),
            muchLater,
            true,
            true,
            None,
          ),
          (
            "be the oldest day once no legacy update history tables exist",
            days,
            Some(muchLater),
            muchLater,
            true,
            false,
            Some(day1),
          ),
          (
            "be nothing without partitions",
            Set.empty[LocalDate],
            Some(muchLater),
            muchLater,
            true,
            false,
            None,
          ),
        )
      ) { (_, days, startAtw, committed, updateHistoryLoaded, legacyTablesExist, expected) =>
        prunable(
          days,
          startAtw,
          committed,
          updateHistoryLoaded = updateHistoryLoaded,
          legacyTablesExist = legacyTablesExist,
        ) shouldBe expected
      }
    }
  }
}
