// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

import { DappSDK, type ListAccountsResult, RemoteAdapter } from '@canton-network/dapp-sdk';

import { config } from './config';
import { Changes, Contract, Info, Owner } from './model';

const sdk = new DappSDK();
const { rpcUrl } = config.walletGateway;
const walletOptions = rpcUrl
  ? { additionalAdapters: [new RemoteAdapter({ name: 'Wallet Gateway', rpcUrl })] }
  : undefined;

export type WalletSession = {
  remote: boolean;
  network?: string;
  validatorAccessToken?: string;
  accounts: ListAccountsResult;
} | null;

export async function session(): Promise<WalletSession> {
  if (!sdk.getConnectedProvider()) return null;
  const { connection, network, provider } = await sdk.status();
  if (!connection.isConnected) return null;
  const accounts = await sdk.listAccounts();
  return {
    remote: provider.providerType === 'remote',
    network: network?.networkId,
    validatorAccessToken: network?.accessToken,
    accounts,
  };
}

export function openApprovalWindow(): Window {
  // Open the SDK's named popup during the click, before the Scan and ledger requests.
  const popup = window.open('', 'wallet-popup', 'width=400,height=600,screenX=200,screenY=200');
  if (!popup) throw new Error('Allow pop-ups for this site and select Confirm in wallet again.');
  popup.focus();
  return popup;
}

export function closeUnusedApprovalWindow(popup: Window): void {
  try {
    if (popup.location.href === 'about:blank') popup.close();
  } catch {
    // The SDK has already navigated the window to the wallet origin.
  }
}

export async function connect(): Promise<WalletSession> {
  await sdk.init(walletOptions);
  await sdk.connect();
  return session();
}

export async function restore(): Promise<WalletSession> {
  await sdk.init(walletOptions);
  return session();
}

export async function disconnect(): Promise<void> {
  await sdk.disconnect();
}

export function watchSession(refresh: () => void, onError: (error: unknown) => void): () => void {
  void sdk.onAccountsChanged(refresh).catch(onError);
  void sdk.onStatusChanged(refresh).catch(onError);
  return () => {
    void sdk.removeOnAccountsChanged(refresh);
    void sdk.removeOnStatusChanged(refresh);
  };
}

function exercise(rules: Contract, choice: string, choiceArgument: object) {
  return {
    ExerciseCommand: {
      templateId: rules.contract.template_id,
      contractId: rules.contract.contract_id,
      choice,
      choiceArgument,
    },
  };
}

function updateSvRightsOwnerBeneficiaries(
  rules: Contract,
  choiceArgument: { name: string; rightsOwnerParty: string; baseInfo: Info; newInfo: Info }
) {
  return exercise(rules, 'DsoRules_UpdateSvRightsOwnerBeneficiaries', choiceArgument);
}

function updateSvRightsOwnerParty(
  rules: Contract,
  choiceArgument: { name: string; currentRightsOwnerParty: string; newRightsOwnerParty: string }
) {
  return exercise(rules, 'DsoRules_UpdateSvRightsOwnerParty', choiceArgument);
}

export function transaction(
  owner: Owner,
  rules: Contract,
  update: Changes
): Parameters<typeof sdk.prepareExecuteAndWait>[0] {
  const synchronizerId = owner.domain_id;
  if (!synchronizerId || rules.domain_id !== synchronizerId) {
    throw new Error('The rights owner and DSO rules must be assigned to the same synchronizer.');
  }
  const disclose = ({ contract }: Contract) => ({
    templateId: contract.template_id,
    contractId: contract.contract_id,
    createdEventBlob: contract.created_event_blob,
    synchronizerId,
  });
  const name = owner.contract.payload.name;
  const party = update.base.rightsOwnerParty;
  const commands = [];
  if (update.updatedAssignments.length) {
    commands.push(
      updateSvRightsOwnerBeneficiaries(rules, {
        name,
        rightsOwnerParty: party,
        baseInfo: update.base,
        newInfo: update.newInfo,
      })
    );
  }
  if (update.rotating) {
    commands.push(
      updateSvRightsOwnerParty(rules, {
        name,
        currentRightsOwnerParty: party,
        newRightsOwnerParty: update.nextParty,
      })
    );
  }
  return {
    actAs: [party],
    commands,
    synchronizerId,
    disclosedContracts: [disclose(rules), disclose(owner)],
  };
}

export async function updateSvRightsOwner(
  owner: Owner,
  rules: Contract,
  update: Changes
): Promise<void> {
  await sdk.prepareExecuteAndWait(transaction(owner, rules, update));
}
