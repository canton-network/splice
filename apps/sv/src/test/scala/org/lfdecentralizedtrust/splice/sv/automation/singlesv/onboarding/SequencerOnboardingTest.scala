// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.sv.automation.singlesv.onboarding

import com.digitalasset.canton.BaseTest
import com.digitalasset.canton.topology.{SequencerId, UniqueIdentifier}
import org.lfdecentralizedtrust.splice.sv.automation.singlesv.onboarding.SequencerOnboarding.{
  ConfiguredSequencer,
  SequentialOnboardingDecision,
  nextSequencerToOnboard,
}
import org.scalatest.wordspec.AnyWordSpec

class SequencerOnboardingTest extends AnyWordSpec with BaseTest {

  private def seq(name: String) =
    SequencerId(UniqueIdentifier.tryFromProtoPrimitive(s"$name::namespace"))

  private val sv1 = seq("sv1")
  private val sv2 = seq("sv2")
  private val sv3 = seq("sv3")
  private val sv4 = seq("sv4")

  private def onboarded(id: SequencerId) = ConfiguredSequencer(id, onboardingCompleted = true)
  private def onboarding(id: SequencerId) = ConfiguredSequencer(id, onboardingCompleted = false)

  "nextSequencerToOnboard" should {

    "do nothing if all configured sequencers are active" in {
      nextSequencerToOnboard(
        Seq(onboarded(sv1), onboarding(sv2)),
        Seq(sv1, sv2),
      ) shouldBe SequentialOnboardingDecision.NothingPending
    }

    "add a single pending sequencer" in {
      nextSequencerToOnboard(
        Seq(onboarded(sv1), onboarding(sv2)),
        Seq(sv1),
      ) shouldBe SequentialOnboardingDecision.Add(sv2)
    }

    "add only the smallest of several pending sequencers, independent of the configuration order" in {
      val configured = Seq(onboarded(sv1), onboarding(sv4), onboarding(sv2), onboarding(sv3))
      nextSequencerToOnboard(configured, Seq(sv1)) shouldBe SequentialOnboardingDecision.Add(sv2)
      nextSequencerToOnboard(configured.reverse, Seq(sv1)) shouldBe SequentialOnboardingDecision
        .Add(sv2)
    }

    "wait while an active sequencer has not completed onboarding" in {
      nextSequencerToOnboard(
        Seq(onboarded(sv1), onboarding(sv2), onboarding(sv4), onboarding(sv3)),
        Seq(sv1, sv2),
      ) shouldBe SequentialOnboardingDecision.WaitForOnboarding(
        pending = Seq(sv3, sv4),
        stillOnboarding = Seq(sv2),
      )
    }

    "continue once the active sequencer has completed onboarding" in {
      nextSequencerToOnboard(
        Seq(onboarded(sv1), onboarded(sv2), onboarding(sv4), onboarding(sv3)),
        Seq(sv1, sv2),
      ) shouldBe SequentialOnboardingDecision.Add(sv3)
    }

    "ignore active sequencers that no SV configures" in {
      val unknown = seq("unknown")
      nextSequencerToOnboard(
        Seq(onboarded(sv1), onboarding(sv2)),
        Seq(sv1, unknown),
      ) shouldBe SequentialOnboardingDecision.Add(sv2)
    }
  }
}
