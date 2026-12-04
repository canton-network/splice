// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';

import { CloudSqlConfigSchema, defaultPostgresImage, SplicePostgresSchema } from './database';
import { defaultActiveMigration, SynchronizerMigrationSchema } from './migrationSchema';

// This is a config that's relevant for all (most) pulumi projects. For project-specific configuration,
// define a config schema in the project itself, and parse the Yaml file there. See e.g. cluster/pulumi/observability/src/config.ts
const PulumiProjectConfigSchema = z.object({
  installDataOnly: z.boolean(),
  isExternalCluster: z.boolean(),
  hasPublicInfo: z.boolean(),
  interAppsDependencies: z.boolean(),
  cloudSql: CloudSqlConfigSchema,
  defaultSplicePostgresConfig: SplicePostgresSchema.default({
    postgresImage: defaultPostgresImage,
  }),
  allowDowngrade: z.boolean(),
  replacePostgresStatefulSetOnChanges: z.boolean().default(false),
  // When true, the PVCs of in-cluster Postgres StatefulSets are deleted together with the
  // StatefulSet (e.g. on `pulumi down`). By default Kubernetes retains them, leaving a volume with
  // stale credentials that a later `up` reattaches (Postgres only applies POSTGRES_PASSWORD when
  // initializing an empty data directory). Only enable on clusters whose data is disposable.
  // Combined with `replacePostgresStatefulSetOnChanges` this also wipes the data whenever the
  // StatefulSet is replaced.
  deletePostgresPvcsOnDelete: z.boolean().default(false),
});
export type PulumiProjectConfig = z.infer<typeof PulumiProjectConfigSchema>;
export const ConfigSchema = z.object({
  synchronizerMigration: SynchronizerMigrationSchema.prefault({
    active: defaultActiveMigration,
    frozenMigrationId: defaultActiveMigration.id,
  }),
  persistentHeapDumps: z.boolean().default(false),
  pulumiProjectConfig: z
    .object({
      default: PulumiProjectConfigSchema,
    })
    .and(
      z.record(
        z.string(),
        PulumiProjectConfigSchema.extend({ cloudSql: CloudSqlConfigSchema.partial() }).partial()
      )
    ),
  // Settings that affect both how node pools are created and how pods are deployed
  // (e.g, how we set labels/taints). Since these are implemented in different pulumi projects,
  // we need to have a common config schema for them.
  kubernetesScheduling: z
    .object({
      computeClasses: z
        .object({
          enabled: z.boolean().default(false),
        })
        .prefault({}),
    })
    .prefault({}),
});

export type Config = z.infer<typeof ConfigSchema>;

export type SingleK8sResourceSchema = z.infer<typeof SingleResourceSchema>;
export const SingleResourceSchema = z
  .object({
    memory: z.string().optional(),
    cpu: z.string().optional(),
    ephemeralStorage: z.string().optional(),
  })
  .optional();

export type K8sResourceSchema = z.infer<typeof K8sResourceSchema>;

export const K8sResourceSchema = z
  .object({
    limits: SingleResourceSchema,
    requests: SingleResourceSchema,
  })
  .optional();

export const EnvVarConfigSchema = z.object({
  name: z.string(),
  value: z.string(),
});

export type EnvVarConfig = z.infer<typeof EnvVarConfigSchema>;
