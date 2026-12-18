// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

import { afterEach, expect, it, vi } from 'vitest';

afterEach(() => {
  vi.unstubAllEnvs();
  vi.unstubAllGlobals();
  vi.resetModules();
});

it('reads the deployed config.js settings and normalizes the validator URL', async () => {
  vi.stubGlobal('window', {
    splice_config: {
      services: {
        validator: { url: 'https://validator.example/api/validator/' },
        walletGateway: { rpcUrl: 'https://wallet.example/rpc', networkId: 'local' },
      },
      auth: {
        authority: 'https://login.example',
        clientId: 'rights-owner',
        audience: 'https://validator.example',
      },
    },
  });
  const { config } = await import('./config');
  expect(config).toEqual({
    validatorUrl: 'https://validator.example/api/validator',
    walletGateway: { rpcUrl: 'https://wallet.example/rpc', networkId: 'local' },
    auth: {
      authority: 'https://login.example',
      clientId: 'rights-owner',
      audience: 'https://validator.example',
    },
  });
});

it('retains the Vite overrides', async () => {
  vi.stubGlobal('window', {
    splice_config: { services: { walletGateway: { networkId: 'local' } } },
  });
  vi.stubEnv('VITE_VALIDATOR_API_URL', 'https://other.example/api/validator');
  vi.stubEnv('VITE_WALLET_NETWORK_ID', 'devnet');
  const { config } = await import('./config');
  expect(config.validatorUrl).toBe('https://other.example/api/validator');
  expect(config.walletGateway.networkId).toBe('devnet');
});
