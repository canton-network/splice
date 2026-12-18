// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

import { type JSX, useState } from 'react';

import { config } from './config';
import { ScanProxyProvider } from './ScanProxyContext';
import { useWalletSession } from './useWalletSession';
import { Workspace } from './Workspace';

const partyStorage = 'splice-rights-owner-party';

export function App({
  accessToken,
  signIn,
}: {
  accessToken?: string;
  signIn?: () => void;
}): JSX.Element {
  const { session, busy, error, toggleConnection } = useWalletSession();
  const [party, setParty] = useState(() => localStorage.getItem(partyStorage) ?? '');
  const accounts = session?.accounts.filter(account => !account.disabled) ?? [];
  const selected =
    accounts.find(account => account.partyId === party) ??
    accounts.find(account => account.primary) ??
    accounts[0];
  const network = selected?.networkId ?? session?.network;
  const expectedNetwork = config.walletGateway.networkId;
  const token = accessToken ?? (signIn ? undefined : session?.validatorAccessToken);
  const networkMismatch = Boolean(selected && expectedNetwork && network !== expectedNetwork);

  return (
    <>
      <header className="top">
        <div className="top-inner">
          <span className="brand">
            <span className="brand-icon" aria-hidden="true">
              ◈
            </span>{' '}
            SV Rights Owner
          </span>
          <button
            type="button"
            className={session ? 'secondary' : 'primary'}
            onClick={() => void toggleConnection()}
            disabled={busy}
          >
            {busy ? 'Connecting…' : session ? 'Disconnect wallet' : 'Connect wallet'}
          </button>
        </div>
      </header>
      <main>
        {error && (
          <p className="error" role="alert">
            {error}
          </p>
        )}
        {!session && !busy && (
          <section className="panel intro">
            <h1>SV Rights Owners dApp</h1>
            <p>
              Connect your Canton wallet to see your SV Node assignments and manage your
              beneficiaries.
            </p>
          </section>
        )}
        {session && !selected && <p role="status">No available wallet accounts.</p>}
        {selected && (
          <div className="account">
            <label htmlFor="account">Connected party</label>
            <select
              id="account"
              value={selected.partyId}
              onChange={event => {
                localStorage.setItem(partyStorage, event.target.value);
                setParty(event.target.value);
              }}
            >
              {accounts.map(account => (
                <option key={account.partyId} value={account.partyId}>
                  {account.partyId}
                </option>
              ))}
            </select>
          </div>
        )}
        {networkMismatch && (
          <p className="error" role="alert">
            Switch your wallet to {expectedNetwork} to manage rights on this network.
          </p>
        )}
        {selected &&
          !token &&
          !networkMismatch &&
          (signIn ? (
            <button className="primary" type="button" onClick={signIn}>
              Sign in to validator
            </button>
          ) : (
            <p role="status">Configure validator sign-in to load your assignments.</p>
          ))}
        {session && selected && token && !networkMismatch && (
          <ScanProxyProvider accessToken={token}>
            <Workspace
              key={JSON.stringify([network, selected.partyId])}
              party={selected.partyId}
              remoteWallet={session.remote}
            />
          </ScanProxyProvider>
        )}
      </main>
    </>
  );
}
