// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import {
  ActiveMigrationInfoSchema,
  DecentralizedSynchronizerMigrationConfig,
  defaultActiveMigration,
  EnvVarConfigSchema,
  K8sResourceSchema,
  SynchronizerMigrationSchema,
} from '@canton-network/splice-pulumi-common';
import { clusterYamlConfig } from '@canton-network/splice-pulumi-common/src/config/config';
import {
  dsyncNameByNodeName,
  fullDSyncNodeName,
} from '@canton-network/splice-pulumi-common/src/config/dsyncNodes';
import { z } from 'zod';

import { StaticSvConfig } from './config';
import { withPhysicalSynchronizers } from './physicalSynchronizerConfig';
import { SyncNodeSchema } from './singleSvConfig';

const SyncOperatorConfigSchema = z
  .object({
    additionalEnvVars: z.array(EnvVarConfigSchema).default([]),
    additionalJvmOptions: z.string().optional(),
    resources: K8sResourceSchema,
  })
  .strict();

const DsyncNodeConfigSchema = SyncNodeSchema.extend({
  syncOperator: SyncOperatorConfigSchema.optional(),
});

// Same as the shared SynchronizerMigrationSchema, but the active migration additionally says whether
// pulumi should run the dsync bootstrap job for it (only relevant for dsyncs, hence not in the shared schema).
const DSyncMigrationSchema = SynchronizerMigrationSchema.extend({
  active: ActiveMigrationInfoSchema.extend({
    bootstrap: z.boolean().default(false),
  }).prefault({ ...defaultActiveMigration, bootstrap: false }),
});

const DSyncSchema = z
  .object({
    migration: DSyncMigrationSchema,
    nodes: z.record(z.string(), DsyncNodeConfigSchema).default({}),
  })
  .transform(dsync => {
    const migrationConfig = new DecentralizedSynchronizerMigrationConfig(dsync.migration);
    return {
      migrationConfig,
      bootstrapActiveMigration: dsync.migration.active.bootstrap,
      nodes: Object.fromEntries(
        Object.entries(dsync.nodes).map(([nodeName, nodeConfig]) => [
          nodeName,
          withPhysicalSynchronizers(nodeConfig, migrationConfig.allMigrations),
        ])
      ),
    };
  });
const DSyncsConfigurationSchema = z.object({
  dsyncs: z.record(z.string(), DSyncSchema).optional(),
});

export type DSyncConfiguration = z.infer<typeof DSyncSchema>;
export type SingleDSyncNodeConfiguration = DSyncConfiguration['nodes'][string];

export const clusterDSyncsConfiguration: Record<string, DSyncConfiguration> = Object.fromEntries(
  Object.entries(DSyncsConfigurationSchema.parse(clusterYamlConfig).dsyncs || {}).map(
    ([dsyncName, dsync]) => [
      dsyncName,
      {
        ...dsync,
        nodes: Object.fromEntries(
          Object.entries(dsync.nodes).map(([nodeName, nodeConfig]) => [
            fullDSyncNodeName(dsyncName, nodeName),
            nodeConfig,
          ])
        ),
      },
    ]
  )
);

const dsyncForNode = (dSyncNodeName: string): DSyncConfiguration => {
  const dsyncName = dsyncNameByNodeName.get(dSyncNodeName);
  if (dsyncName === undefined) {
    throw new Error(
      `No dsync found containing node ${dSyncNodeName}, make sure SPLICE_DSYNC_NODE is of the form <dsyncName>-<nodeName> from the config`
    );
  }
  return clusterDSyncsConfiguration[dsyncName];
};

export const allDSyncNodeNames = (): string[] => {
  return Array.from(dsyncNameByNodeName.keys());
};

export const dSyncNodeNamesInSameDSync = (dSyncNodeName: string): string[] => {
  return Object.keys(dsyncForNode(dSyncNodeName).nodes);
};

export const configForDSyncNode = (dSyncNodeName: string): SingleDSyncNodeConfiguration => {
  return dsyncForNode(dSyncNodeName).nodes[dSyncNodeName];
};

export const dSyncMigrationConfigForNode = (
  dSyncNodeName: string
): DecentralizedSynchronizerMigrationConfig => {
  return dsyncForNode(dSyncNodeName).migrationConfig;
};

// Whether pulumi should bootstrap the dsync of the given node for its active migration
export const dSyncBootstrapActiveMigrationForNode = (dSyncNodeName: string): boolean => {
  return dsyncForNode(dSyncNodeName).bootstrapActiveMigration;
};

// The node whose pulumi stack installs the bootstrap job of the dsync, if it is to be installed: the first node by name,
// as every stack only knows about its own namespace.
export const dSyncBootstrapNodeName = (dSyncNodeName: string): string | undefined => {
  const dsync = dsyncForNode(dSyncNodeName);
  return dsync.bootstrapActiveMigration ? Object.keys(dsync.nodes).sort()[0] : undefined;
};

export const staticSvConfigFromDSyncNodeConfig = (nodeName: string): StaticSvConfig => {
  return {
    auth0ValidatorAppName: '',
    auth0SvAppName: '',
    nodeName: nodeName,
    ingressName: nodeName,
    onboardingName: nodeName,
  };
};
