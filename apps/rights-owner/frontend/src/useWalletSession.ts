// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

import { useEffect, useState } from 'react';

import { errorMessage } from './model';
import * as wallet from './walletGateway';

export function useWalletSession(): {
  session: wallet.WalletSession;
  busy: boolean;
  error: string;
  toggleConnection: () => Promise<void>;
} {
  const [session, setSession] = useState<wallet.WalletSession>(null);
  const [busy, setBusy] = useState(true);
  const [error, setError] = useState('');

  useEffect(() => {
    let active = true;
    void wallet
      .restore()
      .then(restored => {
        if (active) setSession(restored);
      })
      .catch(error => {
        if (active) setError(errorMessage(error));
      })
      .finally(() => {
        if (active) setBusy(false);
      });
    return () => {
      active = false;
    };
  }, []);

  const connected = session !== null;
  useEffect(() => {
    if (!connected) return;
    let active = true;
    let revision = 0;
    async function refresh() {
      const current = ++revision;
      try {
        const updated = await wallet.session();
        if (active && current === revision) setSession(updated);
      } catch (error) {
        if (active && current === revision) setError(errorMessage(error));
      }
    }
    const unwatch = wallet.watchSession(
      () => void refresh(),
      error => {
        if (active) setError(errorMessage(error));
      }
    );
    return () => {
      active = false;
      unwatch();
    };
  }, [connected]);

  async function toggleConnection() {
    setBusy(true);
    setError('');
    try {
      if (session) {
        await wallet.disconnect();
        setSession(null);
      } else {
        setSession(await wallet.connect());
      }
    } catch (error) {
      setError(errorMessage(error));
    } finally {
      setBusy(false);
    }
  }

  return { session, busy, error, toggleConnection };
}
