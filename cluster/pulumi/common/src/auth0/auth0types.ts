// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
export interface Auth0ClientSecret {
  client_id: string;
  client_secret: string;
}

export type Auth0SecretMap = Map<string, Auth0ClientSecret>;

export type Auth0NamespaceAudiences = {
  ledgerApi: string;
  participantAdminApi: string;
  validatorApi?: string; // Empty for dSync namespaces
  svAppApi?: string; // Empty for validator-only namespaces
  syncOperatorApi?: string; // Only set for dSync namespaces
};

export type Auth0NamespaceBackendClientIds = {
  validator?: string;
  svApp?: string;
  splitwell?: string;
  dSync?: string;
};

export type Auth0NamespaceUiClientIds = {
  wallet: string;
  cns: string;
  sv?: string; // Empty for validator-only namespaces
  splitwell?: string;
  walletGateway?: string; // Set for validator namespaces; only used when walletGateway is enabled
};

export type Auth0NamespaceConfig = {
  // TODO(#2873): This is replaced by getApiAudience. Remove after getApiAudience is deemed reliable.
  audiences: Auth0NamespaceAudiences;
  backendClientIds: Auth0NamespaceBackendClientIds;
  uiClientIds?: Auth0NamespaceUiClientIds;
};

// Map<> doesn't work as Pulumi outputs, so we use Record<> here. See https://github.com/pulumi/pulumi/issues/9787
export type NamespacedAuth0Configs = Record<string, Auth0NamespaceConfig>;

export type Auth0Config = {
  namespacedConfigs: NamespacedAuth0Configs;
  auth0Domain: string;
  auth0MgtClientId: string;
  auth0MgtClientSecret: string;
  // TODO(#2873): This is no longer read from the stack output.
  fixedTokenCacheName: string;
};

export interface Auth0ClientAccessToken {
  accessToken: string;
  expiry: Date;
}

export interface Auth0Client {
  getSecrets: () => Promise<Auth0SecretMap>;
  getClientFixedToken: (
    clientId: string,
    clientSecret: string,
    audience: string,
    api: 'ledgerApi' | 'participantAdminApi'
  ) => Promise<string>;
  getCfg: () => Auth0Config;
}

export type Auth0ClusterConfig = {
  cantonNetwork?: Auth0Config;
  svRunbook?: Auth0Config;
  validatorRunbook?: Auth0Config;
  mainnet?: Auth0Config;
  dSync?: Auth0Config;
};
