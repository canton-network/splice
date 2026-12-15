// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import {
  auth0UserNameEnvVarSource,
  CLUSTER_HOSTNAME,
  ExactNamespace,
  exactNamespace,
  imagePullSecret,
  installLedgerApiUserSecret,
  installParticipantAdminApiSecret,
  installSpliceHelmChart,
  type Auth0Client,
} from '@canton-network/splice-pulumi-common';
import {
  configForDSyncNode,
  dSyncBootstrapNodeName,
  dSyncMigrationConfigForNode,
  dSyncNodeNamesInSameDSync,
  installLoopback,
  installParticipant,
} from '@canton-network/splice-pulumi-common-sv';

import { installBootstrapConfigMap } from './bootstrapConfig';
import { installBootstrapJob } from './bootstrapJob';
import { installSyncOperator, installSyncOperatorIngress } from './syncOperator';

function installIngress(xns: ExactNamespace) {
  const dsyncMigrationConfig = dSyncMigrationConfigForNode(xns.logicalName);

  return installSpliceHelmChart(
    xns,
    'ingress-sv',
    'splice-cluster-ingress-runbook',
    {
      withSvIngress: true, // this actually installs too much, but doesn't seem worth having a separate config parameter to avoid that
      ingress: {
        decentralizedSynchronizer: {
          migrationIds: dsyncMigrationConfig.runningMigrations().map(x => x.id.toString()),
        },
      },
      spliceDomainNames: {},
      cluster: {
        hostname: CLUSTER_HOSTNAME,
        svNamespace: xns.logicalName,
        svIngressName: xns.logicalName,
      },
      rateLimit: {
        scan: {
          enable: false,
        },
      },
    },
    dsyncMigrationConfig.active.version,
    { dependsOn: [xns.ns] }
  );
}

// The bootstrap job runs in the namespace of this node but talks to the participants of all nodes of the dsync, and
// secrets cannot be mounted across namespaces, so it gets copies of their admin API credentials.
export function bootstrapAdminApiSecretName(nodeName: string): string {
  return `dsync-participant-admin-api-${nodeName}`;
}

async function installBootstrapAdminApiSecrets(
  auth0Client: Auth0Client,
  xns: ExactNamespace,
  namespace: string
) {
  return Promise.all(
    dSyncNodeNamesInSameDSync(namespace).map(nodeName =>
      installParticipantAdminApiSecret(auth0Client, xns, 'dsync', {
        namespace: nodeName,
        secretName: bootstrapAdminApiSecretName(nodeName),
      })
    )
  );
}

export async function installNode(auth0Client: Auth0Client, namespace: string): Promise<void> {
  // The sv-canton stacks of this node declare the same namespace with istio injection; match them, so the result
  // does not depend on which stack is applied first (the pulumi operator applies them in no particular order).
  const xns = exactNamespace(namespace, true);
  const imagePullDeps = imagePullSecret(xns);
  const loopback = installLoopback(xns);
  const ingress = installIngress(xns);

  const config = configForDSyncNode(namespace);
  const dsyncMigrationConfig = dSyncMigrationConfigForNode(namespace);
  const ledgerApiUserSecret = await installLedgerApiUserSecret(auth0Client, xns, 'dsync', 'dsync');
  const adminApiSecret = await installParticipantAdminApiSecret(auth0Client, xns, 'dsync');
  const participant = await installParticipant(
    {
      xns,
      participant: config.participant,
      logging: config.logging,
      auth0: auth0Client.getCfg(),
      version: dsyncMigrationConfig.active.version,
      migrationId: dsyncMigrationConfig.activeMigrationId,
      adminApiClients: ['dsync'],
      nodeIdentifier: namespace,
      enableAutoInit: true,
      participantAdminUserNameFrom: auth0UserNameEnvVarSource('dsync', true),
    },
    { dependsOn: [...imagePullDeps, ledgerApiUserSecret] }
  );
  const syncOperator = installSyncOperator(
    xns,
    config.syncOperator,
    dsyncMigrationConfig.active.version,
    // The sequencer of the active migration, unlike the participant, which keeps the frozen migration id across LSUs.
    dsyncMigrationConfig.active.id,
    auth0Client.getCfg(),
    participant.db,
    { dependsOn: [...imagePullDeps, participant.chart] }
  );
  const syncOperatorIngress = installSyncOperatorIngress(xns, [syncOperator]);

  // Installed last: the job needs everything this stack installs to be up (the other nodes of the dsync are installed by
  // their own stacks, so it cannot depend on those; the script waits for them itself).
  if (namespace === dSyncBootstrapNodeName(namespace)) {
    const nodeNames = dSyncNodeNamesInSameDSync(namespace);
    // The nodes of the active migration, whose id is the serial of the physical synchronizer the job bootstraps.
    const migrationId = dsyncMigrationConfig.active.id;
    const bootstrapAdminApiSecrets = await installBootstrapAdminApiSecrets(
      auth0Client,
      xns,
      namespace
    );
    const configMap = installBootstrapConfigMap(xns, nodeNames, migrationId);
    installBootstrapJob(
      xns,
      nodeNames,
      migrationId,
      dsyncMigrationConfig.active.version,
      bootstrapAdminApiSecretName,
      configMap,
      [
        ...imagePullDeps,
        ...bootstrapAdminApiSecrets,
        ledgerApiUserSecret,
        adminApiSecret,
        ...loopback,
        ingress,
        participant.chart,
        syncOperator,
        syncOperatorIngress,
      ]
    );
  }
}
