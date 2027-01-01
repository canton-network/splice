// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.store.db

import org.lfdecentralizedtrust.splice.codegen.java.da.time.types.RelTime
import org.lfdecentralizedtrust.splice.codegen.java.splice.cometbft as cometbftCodegen
import org.lfdecentralizedtrust.splice.codegen.java.splice.dso.decentralizedsynchronizer as decentralizedsynchronizerCodegen
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.{DsoRules, DsoRulesConfig}
import org.lfdecentralizedtrust.splice.store.StoreTestBase
import org.lfdecentralizedtrust.splice.util.Contract

import java.util.{Collections, Optional}

trait DsoRulesFixtures extends StoreTestBase {

  /** A DsoRules contract with a fresh contract id, which differs from others by its epoch. */
  protected def dsoRules(epoch: Long): Contract[DsoRules.ContractId, DsoRules] = {
    val synchronizerId = "synchronizer-id"
    val payload = new DsoRules(
      dsoParty.toProtoPrimitive,
      epoch,
      Collections.emptyMap(),
      Collections.emptyMap(),
      userParty(1).toProtoPrimitive,
      new DsoRulesConfig(
        1,
        1,
        new RelTime(1),
        new RelTime(1),
        new RelTime(1),
        new RelTime(1),
        new RelTime(1),
        new decentralizedsynchronizerCodegen.SynchronizerNodeConfigLimits(
          new cometbftCodegen.CometBftConfigLimits(1, 1, 1, 1, 1)
        ),
        1,
        new decentralizedsynchronizerCodegen.DsoDecentralizedSynchronizerConfig(
          Collections.emptyMap(),
          synchronizerId,
          synchronizerId,
        ),
        Optional.empty(),
        Optional.empty(), // voteCooldownTime
        Optional.empty(), // nextScheduledLogicalSynchronizerUpgrade
        Optional.empty(), // svOperationsSwitchOverTimes
        Optional.empty(), // governanceLockManagementConfig
      ),
      Collections.emptyMap(),
      true,
    )
    contract(
      identifier = DsoRules.TEMPLATE_ID_WITH_PACKAGE_ID,
      contractId = new DsoRules.ContractId(nextCid()),
      payload = payload,
    )
  }
}
