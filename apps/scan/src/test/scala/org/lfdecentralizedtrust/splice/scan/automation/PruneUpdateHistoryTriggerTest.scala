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
            "acsSnapshotsUpTo",
            "expected",
          ),
          (
            "be nothing while bulk storage has committed no updates",
            days,
            Some(muchLater),
            CantonTimestamp.MinValue,
            Some(muchLater),
            None,
          ),
          (
            "be nothing with an unlimited analyzable time window",
            days,
            None,
            muchLater,
            Some(muchLater),
            None,
          ),
          (
            "be nothing while the first day is not fully committed to bulk storage",
            days,
            Some(muchLater),
            endOfDay1.minusSeconds(1),
            Some(muchLater),
            None,
          ),
          (
            "be nothing while the first day ends inside the analyzable time window",
            days,
            Some(endOfDay1.minusSeconds(1)),
            muchLater,
            Some(muchLater),
            None,
          ),
          (
            "be the oldest day once it is committed and before the analyzable time window",
            days,
            Some(endOfDay1),
            endOfDay1,
            Some(muchLater),
            Some(day1),
          ),
          (
            "be nothing while there is no ACS snapshot",
            days,
            Some(muchLater),
            muchLater,
            None,
            None,
          ),
          (
            "be nothing while the latest ACS snapshot is before the end of the first day",
            days,
            Some(muchLater),
            muchLater,
            Some(endOfDay1.minusSeconds(1)),
            None,
          ),
          (
            "be the oldest day once the latest ACS snapshot is past it",
            days,
            Some(muchLater),
            muchLater,
            Some(endOfDay1),
            Some(day1),
          ),
          (
            "be the oldest day when several days are prunable",
            days,
            Some(muchLater),
            muchLater,
            Some(muchLater),
            Some(day1),
          ),
          (
            "be nothing without partitions",
            Set.empty[LocalDate],
            Some(muchLater),
            muchLater,
            Some(muchLater),
            None,
          ),
        )
      ) { (_, days, startAtw, committed, acsSnapshotsUpTo, expected) =>
        prunable(days, startAtw, committed, acsSnapshotsUpTo) shouldBe expected
      }
    }
  }
}
