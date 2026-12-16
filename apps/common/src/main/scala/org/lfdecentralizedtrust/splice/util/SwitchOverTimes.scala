// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.util

import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.time.Clock
import java.time.Instant
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.{DsoRules, DsoRulesConfig}

object SwitchOverTimes {

  val NoFeaturedAppChoiceContext = "no-featured-app-choice-context"

  /** Rounds opening at or after this time use the CIP-104 amended (TBAR v1.1)
    * activity-record computation.
    */
  val UseCip104AmendedCalculationAfter = "cip-104/use-amended-calculation-after"

  /** Featured app rights granted or synced at or after this time are hidden from their provider.
    * Must match `hideFeaturedAppRightFromProviderSwitchOverKey` in `DsoRules.daml`.
    *
    * TODO(canton-network/splice-sv-fa-locking#297): make this a default
    */
  val HideFeaturedAppRightFromProvider = "cip-127/hide-featured-app-right-from-provider"

  /** Gates new suspensions of underlocked featured app rights and the archival of suspended rights
    * whose grace period has passed. Lifting a suspension is not gated: a suspension stays until the
    * provider locks enough, whatever this switch-over says. If the switch-over moves into the future,
    * new suspensions and archives stop until it passes again.
    *
    * SV automation checks it as of `now - clockSkewAutomationDelay`, so that the check in Daml on the
    * ledger time also passes.
    * Must match `enableFeaturedAppUnderlockEnforcementSwitchOverKey` in `DsoRules.daml`.
    *
    * TODO(canton-network/splice-sv-fa-locking#297): make this a default
    */
  val EnableFeaturedAppUnderlockEnforcement = "cip-127/enable-featured-app-underlock-enforcement"

  /** The default switch-over times used when founding a new DSO. */
  val defaultSvOperationsSwitchOverTimes: Map[String, CantonTimestamp] = Map(
    NoFeaturedAppChoiceContext -> CantonTimestamp.MinValue,
    UseCip104AmendedCalculationAfter -> CantonTimestamp.MinValue,
  )

  private def hasSwitchedOverAsOf(
      asOf: CantonTimestamp,
      times: java.util.Optional[java.util.Map[String, Instant]],
      key: String,
  ): Boolean = {
    val timeO = Option(times.orElse(java.util.Map.of()).get(key))
    timeO.fold(false)(time => asOf >= CantonTimestamp.assertFromInstant(time))
  }

  /** Whether the switch-over for `key` configured in `config` happened at or before `asOf`. */
  def hasSwitchedOverAsOf(asOf: CantonTimestamp, config: DsoRulesConfig, key: String): Boolean =
    hasSwitchedOverAsOf(asOf, config.svOperationsSwitchOverTimes, key)

  /** Whether the switch-over for `key` configured in `dsoRules` happened at or before `asOf`. */
  def hasSwitchedOverAsOf(asOf: CantonTimestamp, dsoRules: DsoRules, key: String): Boolean =
    hasSwitchedOverAsOf(asOf, dsoRules.config, key)

  private def shouldSwitchOver(clock: Clock, dsoRules: DsoRules, key: String): Boolean =
    hasSwitchedOverAsOf(clock.now, dsoRules, key)

  def omitFeaturedAppRightInChoiceContext(clock: Clock, dsoRules: DsoRules) =
    shouldSwitchOver(clock, dsoRules, NoFeaturedAppChoiceContext)

  def hideFeaturedAppRightFromProvider(clock: Clock, dsoRules: DsoRules): Boolean =
    shouldSwitchOver(clock, dsoRules, HideFeaturedAppRightFromProvider)
}
