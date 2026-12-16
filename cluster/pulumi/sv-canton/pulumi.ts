// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import * as automation from '@pulumi/pulumi/automation';

import { clusterDSyncsConfiguration } from '../common-sv/src/dSyncNode';
import { allSvNamesToDeploy } from '../common-sv/src/dsoConfig';
import { DeploySvRunbook, isDevNet } from '../common/src/config';
import { spliceEnvConfig } from '../common/src/config/envConfig';
// We have to be explicit with the imports here, if we import a module that creates a pulumi resource running the preview will fail
// as we have no pulumi runtime
import {
  activeVersion,
  DecentralizedSynchronizerUpgradeConfig,
  DomainMigrationIndex,
  MigrationInfo,
} from '../common/src/domainMigration';
import {
  maxParallelPulumiOperations,
  OperationLimiter,
  pulumiOptsWithPrefix,
  stack,
} from '../pulumi';
import {
  migrationsFollowingReference,
  parsePreviewGitReference,
  PREVIEW_GIT_REFERENCE_ENV,
} from './src/previewGitReference';

export function pulumiOptsForMigration(
  migration: DomainMigrationIndex,
  sv: string,
  abortSignal: AbortSignal
): {
  parallel: number;
  onOutput: (output: string) => void;
  signal: AbortSignal;
} {
  return pulumiOptsWithPrefix(`[migration=${migration},sv=${sv}]`, abortSignal);
}

export async function stackForMigration(
  nodeName: string,
  migrationId: DomainMigrationIndex,
  requiresExistingStack: boolean,
  nodeType: 'sv' | 'dsync' = 'sv'
): Promise<automation.Stack> {
  return stack(
    'sv-canton',
    `sv-canton.${nodeName}-${nodeType === 'dsync' ? 'serial' : 'migration'}-${migrationId}`,
    requiresExistingStack,
    {
      SPLICE_MIGRATION_ID: migrationId.toString(),
      ...(nodeType === 'sv' ? { SPLICE_SV: nodeName } : {}),
      ...(nodeType === 'dsync' ? { SPLICE_DSYNC_NODE: nodeName } : {}),
    }
  );
}

const migrations = DecentralizedSynchronizerUpgradeConfig.allMigrations;

// The git reference the current preview is being run from, if provided by CI.
export function currentPreviewGitReference(): string | undefined {
  return parsePreviewGitReference(spliceEnvConfig.optionalEnv(PREVIEW_GIT_REFERENCE_ENV));
}

// Shared by all sv-canton operations (sv and dsync nodes) started from this process.
const limiter = new OperationLimiter(maxParallelPulumiOperations);
export const svsToDeploy = allSvNamesToDeploy;

export function runSvCantonForAllMigrations<T>(
  operation: string,
  runForStack: (stack: automation.Stack, migration: MigrationInfo, sv: string) => Promise<T>,
  requiresExistingStack: boolean,
  // allow the ability to force run for the runbook in certain cases
  // this also requires that the cluster is a dev cluster
  // used to ensure down/refresh always takes care of the runbook as well
  forceSvRunbook: boolean = false,
  forceMigrations: DomainMigrationIndex[] = [],
  // when true and SPLICE_PREVIEW_GIT_REFERENCE is set, skip migrations whose
  // releaseReference tracks a different branch than the one we are running from
  onlyMigrationsFollowingCurrentReference: boolean = false
): { name: string; promise: Promise<T> }[] {
  const svsToRunFor = svsToDeploy.concat(
    !DeploySvRunbook && forceSvRunbook && isDevNet ? ['sv'] : []
  );
  return runSvCantonForSvs(
    svsToRunFor,
    operation,
    runForStack,
    requiresExistingStack,
    forceMigrations,
    onlyMigrationsFollowingCurrentReference
  );
}

export function runSvCantonForDsyncForAllMigrations<T>(
  operation: string,
  runForStack: (stack: automation.Stack, migration: MigrationInfo, dsyncNode: string) => Promise<T>,
  requiresExistingStack: boolean
): { name: string; promise: Promise<T> }[] {
  return Object.values(clusterDSyncsConfiguration).flatMap(dsync => {
    return Object.keys(dsync.nodes).flatMap(dsyncNode => {
      return dsync.migrationConfig.allMigrations.map(migration => {
        return {
          name: `${operation}-canton-M${migration.id}-${dsyncNode}`,
          promise: limiter.run(async () => {
            const stack = await stackForMigration(
              dsyncNode,
              migration.id,
              requiresExistingStack,
              'dsync'
            );
            return runForStack(stack, migration, dsyncNode);
          }),
        };
      });
    });
  });
}

export function runSvCantonForSvs<T>(
  svsToRunFor: string[],
  operation: string,
  runForStack: (stack: automation.Stack, migration: MigrationInfo, sv: string) => Promise<T>,
  requiresExistingStack: boolean,
  forceMigrations: DomainMigrationIndex[] = [],
  onlyMigrationsFollowingCurrentReference: boolean = false
): { name: string; promise: Promise<T> }[] {
  const relevantMigrations = onlyMigrationsFollowingCurrentReference
    ? migrationsFollowingReference(
        migrations,
        currentPreviewGitReference(),
        DecentralizedSynchronizerUpgradeConfig.active
      )
    : migrations;
  const migrationIds = relevantMigrations.map(migration => migration.id);
  console.log(
    `Running for migration ${JSON.stringify(migrationIds)} and svs ${JSON.stringify(svsToRunFor)}`
  );
  const migrationsToRunFor: MigrationInfo[] = relevantMigrations.concat(
    forceMigrations
      .filter(migration => {
        return !migrationIds.includes(migration);
      })
      .map(id => {
        return {
          id: id,
          version: activeVersion,
          sequencer: {
            dedicatedBftSequencerDb: true,
          },
        };
      })
  );
  return migrationsToRunFor.flatMap(migration => {
    return svsToRunFor.map(sv => {
      console.error(`Adding operation for migration ${migration.id} and sv ${sv}`);
      return {
        name: `${operation}-canton-M${migration.id}-${sv}`,
        promise: limiter.run(async () => {
          const stack = await stackForMigration(sv, migration.id, requiresExistingStack);
          return runForStack(stack, migration, sv);
        }),
      };
    });
  });
}
