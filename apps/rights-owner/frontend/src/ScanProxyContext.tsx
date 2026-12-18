// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

import { createContext, type JSX, type PropsWithChildren, useContext, useMemo } from 'react';

import { config } from './config';
import { createScanProxy, type ScanProxy } from './scanProxy';

const ScanProxyContext = createContext<ScanProxy | undefined>(undefined);

export function ScanProxyProvider({
  accessToken,
  children,
}: PropsWithChildren<{ accessToken: string }>): JSX.Element {
  const proxy = useMemo(
    () => createScanProxy(new URL(config.validatorUrl, window.location.href).href, accessToken),
    [accessToken]
  );
  return <ScanProxyContext.Provider value={proxy}>{children}</ScanProxyContext.Provider>;
}

export function useScanProxy(): ScanProxy {
  const proxy = useContext(ScanProxyContext);
  if (!proxy) throw new Error('Validator Scan Proxy client is not initialized.');
  return proxy;
}
