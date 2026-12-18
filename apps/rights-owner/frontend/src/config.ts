// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

type RuntimeConfig = {
  services?: {
    validator?: { url?: string };
    walletGateway?: { rpcUrl?: string; networkId?: string };
  };
  auth?: { authority?: string; clientId?: string; audience?: string };
};

declare global {
  interface Window {
    splice_config?: RuntimeConfig;
  }
}

const runtime = globalThis.window?.splice_config;
const env = import.meta.env;

export const config = {
  validatorUrl: (
    env.VITE_VALIDATOR_API_URL ??
    runtime?.services?.validator?.url ??
    '/api/validator'
  ).replace(/\/$/, ''),
  walletGateway: {
    rpcUrl: env.VITE_WALLET_GATEWAY_RPC_URL ?? runtime?.services?.walletGateway?.rpcUrl,
    networkId: env.VITE_WALLET_NETWORK_ID ?? runtime?.services?.walletGateway?.networkId,
  },
  auth: {
    authority: env.VITE_VALIDATOR_AUTHORITY ?? runtime?.auth?.authority,
    clientId: env.VITE_VALIDATOR_CLIENT_ID ?? runtime?.auth?.clientId,
    audience: env.VITE_VALIDATOR_AUDIENCE ?? runtime?.auth?.audience,
  },
};
