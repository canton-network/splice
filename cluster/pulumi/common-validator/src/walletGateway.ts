// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import * as postgres from '@canton-network/splice-pulumi-common/src/postgres';
import * as k8s from '@pulumi/kubernetes';
import * as pulumi from '@pulumi/pulumi';
import {
  Auth0Client,
  CLUSTER_HOSTNAME,
  CnInput,
  ExactNamespace,
  HELM_CHART_TIMEOUT_SEC,
  HELM_MAX_HISTORY_SIZE,
  InstalledHelmChart,
  LogLevel,
  appsKubernetesScheduling,
  getApiAudience,
  getNamespaceConfig,
  installWalletGatewayAdminSecret,
  spliceConfig,
} from '@canton-network/splice-pulumi-common';
import { SplicePlaceholderResource } from '@canton-network/splice-pulumi-common/src/pulumiUtilResources';

import { WalletGatewayConfig } from './config';

export async function installWalletGateway(
  auth0Client: Auth0Client,
  xns: ExactNamespace,
  config: WalletGatewayConfig,
  participantAddress: pulumi.Output<string> | string,
  wgPostgres: postgres.Postgres,
  logLevel: LogLevel | undefined,
  // Without auth, the participant and the validator accept tokens signed with a well-known secret,
  // and the gateway issues such tokens itself instead of delegating to Auth0
  disableAuth: boolean,
  // The gateway talks to the participant's ledger API on startup, so sequence it after the validator
  dependsOn: CnInput<pulumi.Resource>[] = []
): Promise<InstalledHelmChart> {
  const ns = xns.logicalName;

  const publicUrl = `https://walletgateway.${ns}.${CLUSTER_HOSTNAME}`;
  const portfolioUrl = `https://portfolio.${ns}.${CLUSTER_HOSTNAME}`;
  const scanUrl = `https://scan.sv-2.${CLUSTER_HOSTNAME}`;

  const auth = disableAuth ? selfSignedAuth() : await auth0Auth(auth0Client, xns);

  if (spliceConfig.pulumiProjectConfig.installDataOnly) {
    return new SplicePlaceholderResource('wallet-gateway');
  }

  const gateway = new k8s.helm.v3.Release(
    `${ns}-wallet-gateway`,
    {
      name: 'wallet-gateway',
      chart: 'oci://ghcr.io/digital-asset/wallet-gateway/helm/wallet-gateway',
      version: config.version,
      namespace: xns.ns.metadata.name,
      timeout: HELM_CHART_TIMEOUT_SEC,
      maxHistory: HELM_MAX_HISTORY_SIZE,
      values: {
        ...appsKubernetesScheduling,
        oauthSecrets: auth.oauthSecrets,
        extraEnv: [
          {
            name: 'WG_STORE_PASSWORD',
            valueFrom: {
              secretKeyRef: { name: wgPostgres.secretName, key: 'postgresPassword' },
            },
          },
        ],
        config: {
          ...(logLevel ? { logging: { level: logLevel.toLowerCase() } } : {}),
          kernel: {
            id: `splice-${ns}`,
            clientType: 'remote',
            publicUrl,
          },
          // The chart schema requires all of these; upstream defaults except requestSizeLimit
          // and trustProxy (one hop: the istio ingress gateway)
          server: {
            port: 3030,
            allowedOrigins: [portfolioUrl],
            dappPath: '/api/v0/dapp',
            userPath: '/api/v0/user',
            requestSizeLimit: '5mb',
            requestRateLimit: 10000,
            trustProxy: 1,
            signingWorker: { pollInterval: 5000 },
          },
          store: {
            connection: {
              type: 'postgres',
              host: wgPostgres.address,
              port: 5432,
              user: wgPostgres.userName,
              passwordEnv: 'WG_STORE_PASSWORD',
              database: 'wg_store',
            },
          },
          signingStore: {
            connection: {
              type: 'postgres',
              host: wgPostgres.address,
              port: 5432,
              user: wgPostgres.userName,
              passwordEnv: 'WG_STORE_PASSWORD',
              database: 'wg_signing_store',
            },
          },
          bootstrap: {
            idps: [auth.idp],
            networks: [
              {
                id: `canton:${ns}`,
                name: `Splice ${ns}`,
                description: `Splice ${ns} wallet gateway network`,
                identityProviderId: auth.idp.id,
                ledgerApi: { baseUrl: pulumi.interpolate`http://${participantAddress}:7575` },
                auth: auth.userAuth,
                adminAuth: auth.adminAuth,
              },
            ],
          },
        },
      },
    },
    { dependsOn }
  );

  new k8s.helm.v3.Release(
    `${ns}-portfolio`,
    {
      name: 'portfolio',
      chart: 'oci://ghcr.io/digital-asset/splice-portfolio/helm/splice-portfolio',
      version: config.portfolioVersion,
      namespace: xns.ns.metadata.name,
      timeout: HELM_CHART_TIMEOUT_SEC,
      maxHistory: HELM_MAX_HISTORY_SIZE,
      values: {
        ...appsKubernetesScheduling,
        config: {
          amulet: {
            validatorUrl: `https://wallet.${ns}.${CLUSTER_HOSTNAME}/api/validator`,
            registry: scanUrl,
          },
          token: {
            validatorUrl: `https://wallet.${ns}.${CLUSTER_HOSTNAME}/api/validator`,
            registries: [{ url: scanUrl, name: 'Amulet registry' }],
          },
        },
      },
    },
    { dependsOn }
  );

  return gateway;
}

type GatewayAuth = {
  idp: { id: string; [key: string]: unknown };
  // How the gateway obtains ledger API tokens for its users
  userAuth: Record<string, unknown>;
  // How the gateway obtains its own ledger API token, as the participant admin user, so it can
  // allocate parties and grant user rights
  adminAuth: Record<string, unknown>;
  oauthSecrets: Record<string, unknown>;
};

async function auth0Auth(auth0Client: Auth0Client, xns: ExactNamespace): Promise<GatewayAuth> {
  const ns = xns.logicalName;
  const auth0Cfg = auth0Client.getCfg();
  const nsAuth0 = getNamespaceConfig(auth0Cfg, ns);
  if (!nsAuth0.uiClientIds.walletGateway) {
    throw new Error(`No wallet gateway Auth0 client configured for namespace ${ns}`);
  }
  const adminSecret = await installWalletGatewayAdminSecret(auth0Client, xns);
  return {
    idp: {
      id: 'idp-auth0',
      type: 'oauth',
      issuer: `https://${auth0Cfg.auth0Domain}/`,
      configUrl: `https://${auth0Cfg.auth0Domain}/.well-known/openid-configuration`,
    },
    userAuth: {
      method: 'authorization_code',
      audience: getApiAudience('ledgerApi', ns),
      scope: 'openid daml_ledger_api offline_access',
      clientId: nsAuth0.uiClientIds.walletGateway,
    },
    // Reuses the validator backend client, i.e. the participant admin user
    adminAuth: {
      method: 'client_credentials',
      audience: getApiAudience('ledgerApi', ns),
      scope: 'daml_ledger_api',
      clientId: nsAuth0.backendClientIds.validator,
      clientSecretEnv: 'OAUTH2_ADMIN_CLIENT_SECRET',
    },
    oauthSecrets: {
      OAUTH2_ADMIN_CLIENT_SECRET: {
        secretRef: { name: adminSecret.metadata.name, key: 'client-secret' },
      },
    },
  };
}

// Matches what the splice-participant and splice-validator charts hardcode for `disableAuth`. The
// Portfolio UI calls the validator API with the gateway's ledger API tokens, so these carry the
// validator API's audience, which the participant accepts as well.
function selfSignedAuth(): GatewayAuth {
  const issuer = 'self-signed';
  const tokens = {
    method: 'self_signed',
    issuer,
    audience: 'https://validator.example.com',
    scope: 'daml_ledger_api',
    clientSecret: 'unsafe',
  };
  return {
    idp: { id: 'idp-self-signed', type: 'self_signed', issuer },
    // The client ID is only the login form's default: users log in with their ledger API user ID
    userAuth: { ...tokens, clientId: 'ledger-api-user' },
    adminAuth: { ...tokens, clientId: 'ledger-api-user' },
    oauthSecrets: {},
  };
}
