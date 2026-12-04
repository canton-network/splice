// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import {
  DecentralizedSynchronizerMigrationConfig,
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

const DSyncSchema = z
  .object({
    migration: SynchronizerMigrationSchema,
    nodes: z.record(z.string(), DsyncNodeConfigSchema).default({}),
  })
  .transform(dsync => {
    const migrationConfig = new DecentralizedSynchronizerMigrationConfig(dsync.migration);
    return {
      migrationConfig,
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

export const staticSvConfigFromDSyncNodeConfig = (nodeName: string): StaticSvConfig => {
  return {
    auth0ValidatorAppName: '',
    auth0SvAppName: '',
    nodeName: nodeName,
    ingressName: nodeName,
    onboardingName: nodeName,
  };
};
