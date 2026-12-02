// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import {
  activeVersion,
  Auth0Client,
  auth0UserNameEnvVarSource,
  config,
  DecentralizedSynchronizerUpgradeConfig,
  exactNamespace,
  imagePullSecretWithNonDefaultServiceAccount,
  installLedgerApiUserSecret,
  installTopologyKeyMonitor,
  installTopologyKeyMonitorAdminApiTokenSecrets,
} from '@canton-network/splice-pulumi-common';
import {
  configForSv,
  installParticipant,
  StaticSvConfig,
  svConfigs,
  svRunbookConfig,
} from '@canton-network/splice-pulumi-common-sv';
import { readBackupConfig } from '@canton-network/splice-pulumi-common-validator/src/backup';

import { installSvApps } from './sv';

// The SV runbook restores its identity from either a GCP dump or a local file,
// see setupBootstrapping in sv-runbook. readBackupConfig only reports the GCP
// one, so both are checked before letting Canton create an identity. This env
// var is only ever set for the runbook, so it is scoped to that node below.
const participantIdentitiesFile = config.optionalEnv('PARTICIPANT_IDENTITIES_FILE');

export async function installNode(sv: string, auth0Client: Auth0Client): Promise<void> {
  const staticConfig = findStaticConfigOrFail(sv);
  const isSvRunbook = staticConfig.nodeName === svRunbookConfig.nodeName;
  const config = configForSv(staticConfig.nodeName);
  const xns = exactNamespace(staticConfig.nodeName, true, false);
  const serviceAccountName = 'sv';
  const imagePullDeps = imagePullSecretWithNonDefaultServiceAccount(xns, serviceAccountName);
  const auth0Config = auth0Client.getCfg();
  const ledgerApiUserSecret = installLedgerApiUserSecret(auth0Client, xns, 'sv', 'sv');
  const ledgerApiUserSecretSource = auth0UserNameEnvVarSource('sv', true);
  if (!isSvRunbook) {
    await installSvApps(xns, staticConfig, config, auth0Client, []);
  }
  const backupConfig = await readBackupConfig();
  const version = config.versionOverride ?? activeVersion;
  const secrets =
    !(config.participant?.disableParticipantAdminApiAuth ?? false) &&
    config.topologyKeyMonitor?.enable
      ? installTopologyKeyMonitorAdminApiTokenSecrets(xns)
      : undefined;
  const participant = await installParticipant(
    {
      xns,
      participant: config.participant,
      logging: config.logging,
      auth0: auth0Config,
      version,
      migrationId: DecentralizedSynchronizerUpgradeConfig.activeMigrationId,
      disableProtection: isSvRunbook,
      participantAdminUserNameFrom: ledgerApiUserSecretSource,
      imagePullServiceAccountName: serviceAccountName,
      adminApiClients: ['validator', 'sv'],
      nodeIdentifier: staticConfig.onboardingName,
      enableAutoInit:
        !backupConfig.bootstrappingDumpConfig && !(isSvRunbook && participantIdentitiesFile),
      enableTopologyKeyMonitorAccess: config.topologyKeyMonitor?.enable,
    },
    { dependsOn: [...imagePullDeps, ledgerApiUserSecret, ...(secrets ?? [])] }
  );
  if (config.topologyKeyMonitor) {
    installTopologyKeyMonitor(
      xns,
      'participant',
      config.topologyKeyMonitor,
      version,
      serviceAccountName,
      config.participant?.disableParticipantAdminApiAuth,
      { dependsOn: [...imagePullDeps, participant.chart, ...(secrets ?? [])] }
    );
  }
}

function findStaticConfigOrFail(sv: string): StaticSvConfig {
  const svConfig = svConfigs.concat([svRunbookConfig]).find(config => {
    return config.nodeName === sv;
  });
  if (svConfig === undefined) {
    throw new Error(`No sv config found for ${sv}`);
  } else {
    return svConfig;
  }
}
