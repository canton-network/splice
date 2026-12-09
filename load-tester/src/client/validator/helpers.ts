// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import BigNumber from 'bignumber.js';
import { Counter, Trend } from 'k6/metrics';

import { syncRetryUndefined, syncRetryUntil } from '../../utils';
import {
  FeaturedAppRightSpec,
  GetBalanceResponse,
  GetDsoInfoProxyResponse,
  damlFeaturedAppKinds,
} from './models';
import { ValidatorClient } from './validator';

const createOfferLatency = new Trend('create_offer_latency', true);
const offerSyncLatency = new Trend('offer_sync_latency', true);
const acceptOfferLatency = new Trend('accept_offer_latency', true);

const transfersCompleted = new Counter('transfers_completed');
const transfersFailed = new Counter('transfers_failed');

// Locked amulets that are neither FA locks nor pending transfers (e.g. expired transfer locks) still
// count, so lock a bit more than the threshold
const lockMarginCC = 1000;
// Default minimumLockAmount of the governance lock config
const defaultMinLockCC = '10000';
// Below the Daml limit of 100,000,000 CC per tap
const maxTapCC = 90_000_000;

const dsoInfoCacheMs = 10 * 60 * 1000;
// Per walletBaseUrl, cached per VU
const dsoInfoCache: Map<string, { info: GetDsoInfoProxyResponse; checkedAt: number }> = new Map();

function getDsoInfo(validatorClient: ValidatorClient): GetDsoInfoProxyResponse | undefined {
  const cached = dsoInfoCache.get(validatorClient.validatorBaseUrl);
  if (cached && Date.now() - cached.checkedAt < dsoInfoCacheMs) {
    return cached.info;
  }
  const info = validatorClient.v0.scanProxy.getDsoInfo();
  if (info !== undefined) {
    dsoInfoCache.set(validatorClient.validatorBaseUrl, { info, checkedAt: Date.now() });
  }
  return info;
}

// Parties that were already warned about, per VU
const cannotTapWarned: Set<string> = new Set();

const sufficientLockCacheMs = 10 * 60 * 1000;
// Per party, the required amount that its locks were last seen to reach, cached per VU.
// Locks don't shrink by themselves and the load tester never removes them, so we skip the balance
// check until the entry gets old or the required amount changes.
const sufficientLockCache: Map<string, { required: string; checkedAt: number }> = new Map();

// Taps and locks until the party's full featured app locks reach the lock threshold of the wanted
// app kind. Returns false if it used this iteration for that, true if the caller can go on.
// If the lock can't be checked or created, the caller can only go on if the party already has its
// right, so that we never grant a right without a lock.
function ensureFeaturedAppLock(
  validatorClient: ValidatorClient,
  partyId: string,
  wanted: FeaturedAppRightSpec,
  hasRight: boolean,
  isDevNet: boolean,
): boolean {
  const info = getDsoInfo(validatorClient);
  if (info === undefined) {
    console.warn('Cannot look up the featured app lock threshold');
    return hasRight;
  }
  const cfg = info.dso_rules.contract.payload.config.governanceLockManagementConfig;
  const threshold = new BigNumber(
    (() => {
      switch (wanted.kind) {
        case 'asset':
          return cfg?.featuredAppAssetLockThreshold ?? '25000000';
        case 'asset_moving':
          return cfg?.featuredAppAssetMovingLockThreshold ?? '5000000';
        case 'basic':
        case undefined:
          return cfg?.featuredAppBasicLockThreshold ?? '5000000';
      }
    })(),
  );
  const required = threshold.plus(lockMarginCC);
  const cached = sufficientLockCache.get(partyId);
  if (
    cached &&
    cached.required === required.toFixed(10) &&
    Date.now() - cached.checkedAt < sufficientLockCacheMs
  ) {
    return true;
  }
  const balance = syncRetryUndefined(validatorClient.v0.wallet.getBalance);
  if (balance === undefined) {
    return hasRight;
  }
  // effective_locked_qty counts all locked amulets of the party, but the SV underlock automation
  // only counts its full featured app locks. Leave out the funds of pending outgoing transfers.
  // The FA lock itself is a GovernanceLock, so it isn't in this list.
  const offers = validatorClient.v0.wallet.listTransferOffers();
  if (offers === undefined) {
    return hasRight;
  }
  const pendingOutgoing = offers.transfers
    .filter(o => o.payload.transfer.sender === partyId)
    .reduce((sum, o) => sum.plus(o.payload.transfer.amount), new BigNumber(0));
  const allLocked = new BigNumber(balance.effective_locked_qty);
  const locked = allLocked.minus(pendingOutgoing);
  if (locked.gte(required)) {
    sufficientLockCache.set(partyId, { required: required.toFixed(10), checkedAt: Date.now() });
    return true;
  }
  const minLockCC = new BigNumber(
    info.amulet_rules.contract.payload.configSchedule.initialValue.governanceLockConfig
      ?.minimumLockAmount ?? defaultMinLockCC,
  );
  const missing = BigNumber.max(required.minus(locked), minLockCC);
  const unlocked = new BigNumber(balance.effective_unlocked_qty);
  if (unlocked.lt(missing)) {
    if (!isDevNet) {
      if (!cannotTapWarned.has(partyId)) {
        cannotTapWarned.add(partyId);
        console.warn(`Cannot tap the featured app lock of ${partyId} outside DevNet`);
      }
      return hasRight;
    }
    const tapCC = BigNumber.min(missing.minus(unlocked).plus(lockMarginCC), maxTapCC);
    // The tap amount is in USD, 5% more absorbs changes of the amulet price
    const tapUsd = tapCC.times(info.latest_mining_round.contract.payload.amuletPrice).times(1.05);
    if (validatorClient.v0.wallet.tap(tapUsd.toFixed(10))) {
      waitForBalanceChange(validatorClient, b =>
        new BigNumber(b.effective_unlocked_qty).gt(unlocked),
      );
    }
    return false;
  }
  console.log(`Locking ${missing.toFixed(10)} CC for the featured app right of ${partyId}`);
  if (validatorClient.v0.wallet.createFeaturedAppLock(missing.toFixed(10), partyId) !== undefined) {
    waitForBalanceChange(validatorClient, b => new BigNumber(b.effective_locked_qty).gt(allLocked));
  }
  return false;
}

// Waits until the wallet store has ingested a tap or lock request of this iteration, so that the
// next iteration doesn't tap or lock the same amount again. On a timeout, the next iteration
// checks the balance again. This doesn't coordinate VUs: two VUs that pick the same user at the
// same time can both lock the missing amount.
function waitForBalanceChange(
  validatorClient: ValidatorClient,
  changed: (balance: GetBalanceResponse) => boolean,
): void {
  syncRetryUntil(validatorClient.v0.wallet.getBalance, b => b !== undefined && changed(b));
}

export function doIfOnboarded(
  validatorClient: ValidatorClient,
  isDevNet: boolean,
  action: () => void,
): void {
  const userStatus = validatorClient.v0.wallet.userStatus();
  if (userStatus?.user_onboarded && userStatus?.user_wallet_installed) {
    const wanted = validatorClient.featured;
    if (
      wanted &&
      wanted.lock &&
      !ensureFeaturedAppLock(
        validatorClient,
        userStatus.party_id,
        wanted,
        userStatus.has_featured_app_right,
        isDevNet,
      )
    ) {
      // Lock before the grant, so that the right isn't flagged as underlocked in between
      return;
    }
    if (!userStatus.has_featured_app_right && wanted) {
      validatorClient.v0.wallet.selfGrantFeatureAppRight(wanted);
    } else if (userStatus.has_featured_app_right && wanted === false) {
      validatorClient.v0.wallet.cancelFeaturedAppRights();
    } else if (
      userStatus.has_featured_app_right &&
      wanted &&
      hasOtherFeaturedAppRight(validatorClient, userStatus.party_id, wanted)
    ) {
      // Wrong config: cancel the right, a later iteration grants it with the wanted config
      validatorClient.v0.wallet.cancelFeaturedAppRights();
    } else {
      action();
    }
  } else {
    validatorClient.v0.register();
  }
}

// Whether the party's featured app right is known to differ from the wanted config.
// Returns false if the right can't be looked up, so that we never cancel rights based on guesses.
function hasOtherFeaturedAppRight(
  validatorClient: ValidatorClient,
  partyId: string,
  wanted: FeaturedAppRightSpec,
): boolean {
  const right =
    validatorClient.v0.scanProxy.lookupFeaturedAppRight(partyId)?.featured_app_right?.payload;
  if (right === undefined) {
    return false;
  }
  const actualWeight = right.activityWeight == null ? undefined : Number(right.activityWeight);
  const actualOpsParties = right.opsParties ?? undefined;
  const matches =
    (right.appKind ?? undefined) === (wanted.kind && damlFeaturedAppKinds[wanted.kind]) &&
    actualWeight === wanted.weight &&
    JSON.stringify(actualOpsParties) === JSON.stringify(wanted.opsParties);
  if (!matches) {
    console.log(
      `Featured app right of ${partyId} is ${JSON.stringify(right)}, wanted ${JSON.stringify(wanted)}`,
    );
  }
  return !matches;
}

export function sendAndWaitForTransferOffer(
  sender: ValidatorClient,
  receiver: ValidatorClient,
  amount: string,
): void {
  const startTime = Date.now();

  const receiverParty = receiver.partyId()!; // assumes doIfOnboarded has been called for receiver
  try {
    const transferOffer = sender.v0.wallet.createTransferOffer(amount, receiverParty);

    if (transferOffer) {
      const createdOfferTime = Date.now();
      createOfferLatency.add(createdOfferTime - startTime);

      const receivingOffer = syncRetryUndefined(() =>
        receiver.v0.wallet
          .listTransferOffers()
          ?.transfers.find(o => o.contract_id === transferOffer.output.transfer_instruction_cid),
      );

      const syncOfferTime = Date.now();
      offerSyncLatency.add(syncOfferTime - createdOfferTime);

      if (receivingOffer) {
        receiver.v0.wallet.acceptTransferOffer(receivingOffer.contract_id);

        const acceptOfferTime = Date.now();
        acceptOfferLatency.add(acceptOfferTime - syncOfferTime);

        transfersCompleted.add(1);
      }
    } else {
      console.error('We expected a transfer offer from the sending side');
      transfersFailed.add(1);
    }
  } catch (e) {
    console.error(`Transfer failed with ${e}`);
    transfersFailed.add(1);
  }
}

export function waitForBalance(
  client: ValidatorClient,
  minBalanceThreshold: number,
  topUpAmount: string,
  admin: ValidatorClient,
  isDevNet: boolean,
): GetBalanceResponse | undefined {
  const balance = syncRetryUndefined(client.v0.wallet.getBalance);
  if (balance && BigNumber(balance?.effective_unlocked_qty).lte(minBalanceThreshold)) {
    if (isDevNet) {
      client.v0.wallet.tap(topUpAmount);
      const balance = syncRetryUndefined(client.v0.wallet.getBalance);
      return balance;
    } else {
      // In non-devnet environments, users must be sent amulets from the validator admin. The validator admin will have to have
      //  its wallet balance topped up manually
      sendAndWaitForTransferOffer(admin, client, topUpAmount);
      const balance = syncRetryUndefined(client.v0.wallet.getBalance);

      if (!balance || BigNumber(balance.effective_unlocked_qty).lte(minBalanceThreshold)) {
        console.error('Failed to topup the client from the validator operator');
      }
    }
  } else {
    return balance;
  }
}
