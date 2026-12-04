// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import * as pulumi from '@pulumi/pulumi';
import * as _ from 'lodash';
import {
  DecentralizedSynchronizerUpgradeConfig,
  EnvVarConfigSchema,
  KmsConfigSchema,
  LogLevelSchema,
  K8sResourceSchema,
  TopologyKeyMonitorConfigSchema,
} from '@canton-network/splice-pulumi-common';
import { ValidatorAppConfigSchema } from '@canton-network/splice-pulumi-common-validator/src/config';
import { clusterYamlConfig } from '@canton-network/splice-pulumi-common/src/config/config';
import { mergeConfigFragments } from '@canton-network/splice-pulumi-common/src/config/configLoader';
import { CnChartVersionSchema } from '@canton-network/splice-pulumi-common/src/config/versionSchema';
import util from 'node:util';
import { z } from 'zod';

import { FlywayMigrationToWaitForSchema } from './bigQueryFlywayMigration';
import { TopologySnapshotSchema } from './config';
import {
  CloudSqlWithOverrideConfigSchema,
  PhysicalSynchronizersConfigOverridesSchema,
  SvCantonBftConfig,
  SvCantonBftConfigSchema,
  SvMediatorConfig,
  SvMediatorConfigSchema,
  SvSequencerConfig,
  SvSequencerConfigSchema,
} from './physicalSynchronizerConfig';
import { CatchupTestSchema } from './testing';

const CantonPruningSchema = z
  .object({
    enabled: z.boolean().optional(),
    cron: z.string().optional(),
    maxDuration: z.string().optional(),
    retentionPeriod: z.string().optional(),
  })
  .optional();
const SvParticipantConfigSchema = z
  .object({
    kms: KmsConfigSchema.optional(),
    bftSequencerConnection: z.boolean().optional(),
    enableKeyDownload: z.boolean().optional(),
    additionalEnvVars: z.array(EnvVarConfigSchema).default([]),
    additionalJvmOptions: z.string().optional(),
    cloudSql: CloudSqlWithOverrideConfigSchema,
    resources: K8sResourceSchema,
  })
  .strict();
const Auth0ConfigSchema = z
  .object({
    name: z.string().optional(),
    clientId: z.string().optional(),
  })
  .strict();
const AppsPgConfigSchema = z
  .object({
    cloudSql: CloudSqlWithOverrideConfigSchema,
  })
  .strict();
const SvAppConfigSchema = z
  .object({
    additionalEnvVars: z.array(EnvVarConfigSchema).default([]),
    additionalJvmOptions: z.string().optional(),
    auth0: Auth0ConfigSchema.optional(),
    // defaults to {svName}-id if not set
    svIdKeyGcpSecret: z.string().optional(),
    permissionedSynchronizer: z.boolean().optional(),
    // Map of package name -> list of versions to explicitly unvet
    additionalPackagesToUnvet: z.record(z.string(), z.array(z.string())).optional(),
    resources: K8sResourceSchema,
  })
  .strict();
const BulkStorageConfigSchema = z
  .object({
    enabled: z.boolean(),
    // copy the bulk storage objects before the Scan's history start from
    // other SVs; on by default in Scan
    backfilling: z
      .object({
        enabled: z.boolean(),
      })
      .optional(),
    // load the update history before the Scan's history start from its bulk
    // storage; on by default in Scan
    updateHistoryLoad: z
      .object({
        enabled: z.boolean(),
      })
      .optional(),
  })
  .refine(c => c.enabled || !c.updateHistoryLoad?.enabled, {
    message: 'updateHistoryLoad.enabled needs bulk storage enabled',
  })
  // Both are on by default in Scan, so turning backfilling off needs the
  // load turned off explicitly. Without bulk storage, Scan ignores both.
  .refine(
    c => !c.enabled || c.backfilling?.enabled !== false || c.updateHistoryLoad?.enabled === false,
    {
      message:
        'updateHistoryLoad.enabled needs backfilling.enabled: to turn backfilling off, set updateHistoryLoad.enabled to false too',
    }
  );

export type BulkStorageConfig = z.infer<typeof BulkStorageConfigSchema>;

// 1. Extract ScanBigQueryConfigSchema to validate all Datastream settings.
//    All new fields are optional to ensure existing deployments do not fail parsing.
const SECONDS_PER_DAY = 24 * 3600;
// The legacy Datastream's dataFreshness on prod-like clusters, which
// becomes its tables' max_staleness when it creates them. Existing
// tables must be altered by hand, see
// https://github.com/canton-network/splice/issues/2011
export const LEGACY_DATASTREAM_DATA_FRESHNESS_SECONDS = 4 * 3600;
export const ScanBigQueryConfigSchema = z
  .object({
    dataset: z.string(),
    prefix: z.string(),
    enableLegacyDatastream: z.boolean().default(true),
    enableStagProdDatastream: z.boolean().default(true),
    legacyDesiredState: z.enum(['RUNNING', 'PAUSED']).default('RUNNING'),
    stagProdDesiredState: z.enum(['RUNNING', 'PAUSED']).default('RUNNING'),
    // Alert when a legacy Datastream table's max_staleness is below this,
    // e.g. when it was lowered for debugging and not raised again.
    legacyMinSafeStalenessSeconds: z
      .number()
      .int()
      .positive()
      .default(LEGACY_DATASTREAM_DATA_FRESHNESS_SECONDS),
    retentionPeriodSeconds: z
      .number()
      .min(3 * SECONDS_PER_DAY, {
        message: 'Value must be at least 3 days (259,200 seconds)',
      })
      .refine(v => v % SECONDS_PER_DAY === 0, {
        message: 'Value must be an exact number of days, expressed in seconds',
      })
      .default(7 * SECONDS_PER_DAY),
    flywayMigrationToWaitFor: FlywayMigrationToWaitForSchema,
  })
  .strict(); // Keeps strict mode safe now that all known fields are explicitly defined

// 2. Single source of truth: infer the TypeScript type directly from the Zod schema
export type ScanBigQueryConfig = z.infer<typeof ScanBigQueryConfigSchema>;
// 3. Update ScanAppConfigSchema to reference the extracted sub-schema
const ScanAppConfigSchema = z
  .object({
    bigQuery: ScanBigQueryConfigSchema.optional(),
    bulkStorage: BulkStorageConfigSchema.optional(),
    additionalEnvVars: z.array(EnvVarConfigSchema).default([]),
    additionalJvmOptions: z.string().optional(),
    resources: K8sResourceSchema,
  })
  .strict();

const SvValidatorAppConfigSchema = z
  .object({
    walletUser: z.string().optional(),
    // TODO(#2389) inline env var into config.yaml
    sweep: z
      .object({
        fromEnv: z.string(),
      })
      .optional(),
    auth0: Auth0ConfigSchema.optional(),
    // Map of package name -> list of versions to explicitly unvet
    additionalPackagesToUnvet: z.record(z.string(), z.array(z.string())).optional(),
    resources: K8sResourceSchema,
  })
  .and(ValidatorAppConfigSchema);
// things here are declared optional even when they aren't, to allow partial overrides of defaults
// TODO(DACH-NY/canton-network-internal#4859) the above is no longer true since defaults were removed.
//   We should remove .optional() from required fields.
const SingleSvConfigSchema = z
  .object({
    publicName: z.string().optional(),
    subdomain: z.string().optional(),
    participant: SvParticipantConfigSchema.optional(),
    sequencer: SvSequencerConfigSchema.prefault({}),
    mediator: SvMediatorConfigSchema.prefault({}),
    cantonBft: SvCantonBftConfigSchema.optional(),
    physicalSynchronizerOverrides: PhysicalSynchronizersConfigOverridesSchema.prefault({}),
    appsPg: AppsPgConfigSchema.optional(),
    svApp: SvAppConfigSchema.optional(),
    scanApp: ScanAppConfigSchema.optional(),
    validatorApp: SvValidatorAppConfigSchema.optional(),
    pruning: z
      .object({
        sequencer: z
          .object({
            enabled: z.boolean().optional(),
            pruningInterval: z.string().optional(),
            retentionPeriod: z.string().optional(),
          })
          .optional(),
        cantonBft: CantonPruningSchema,
        mediator: CantonPruningSchema,
        participant: CantonPruningSchema,
      })
      .optional(),
    logging: z
      .object({
        appsLogLevel: LogLevelSchema,
        appsAsync: z.boolean().default(false),
        cantonLogLevel: LogLevelSchema,
        cantonStdoutLogLevel: LogLevelSchema.optional(),
        // Log level for the Splice apps' HTTP request logging (org.lfdecentralizedtrust.splice.admin.api)
        apiRequestLogLevel: LogLevelSchema.optional(),
        // Log level for the Canton nodes' Ledger-API audit logging (com.digitalasset.canton.logging.audit)
        // Falls back to `apiRequestLogLevel` when not specified
        cantonApiRequestLogLevel: LogLevelSchema.optional(),
        cantonAsync: z.boolean().default(false),
      })
      .optional(),
    periodicSnapshots: z.object({ topology: TopologySnapshotSchema.optional() }).optional(),
    topologyKeyMonitor: TopologyKeyMonitorConfigSchema.optional(),
    testing: z.object({ catchup: CatchupTestSchema.optional() }).optional(),
    versionOverride: CnChartVersionSchema.optional(),
  })
  .strict()
  .transform(({ physicalSynchronizerOverrides, sequencer, mediator, cantonBft, ...svConfig }) => {
    // Implicit config merging is confusing but for now I don't really see a better way of introducting these overrides.
    // Perhaps a proper revisit of the synchronizerMigration config structure will lead to a better solution here.
    const physicalSynchronizers = DecentralizedSynchronizerUpgradeConfig.allMigrations.map(
      migration => {
        const mergedSequencer = mergeConfigFragments(
          sequencer,
          physicalSynchronizerOverrides[migration.id]?.sequencer || {}
        ) as SvSequencerConfig;
        return [
          migration.id,
          {
            mediator: mergeConfigFragments(
              mediator,
              physicalSynchronizerOverrides[migration.id]?.mediator || {}
            ) as SvMediatorConfig,
            sequencer: mergedSequencer,
            cantonBft: mergeConfigFragments(
              _.pick(mergedSequencer, ['cloudSql', 'splicePostgres']),
              cantonBft || {},
              physicalSynchronizerOverrides[migration.id]?.cantonBft || {}
            ) as SvCantonBftConfig,
          },
        ];
      }
    );
    return {
      ...svConfig,
      physicalSynchronizers: _.fromPairs(physicalSynchronizers),
    };
  });
const AllSvsConfigurationSchema = z.record(z.string(), SingleSvConfigSchema);
const SvsConfigurationSchema = z.object({
  svs: AllSvsConfigurationSchema,
});

type SingleSvConfig = z.infer<typeof AllSvsConfigurationSchema>;
export type SingleSvConfiguration = z.infer<typeof SingleSvConfigSchema>;

const clusterSvsConfiguration: SingleSvConfig = SvsConfigurationSchema.parse(clusterYamlConfig).svs;

export const allConfiguredSvs: string[] = Object.keys(clusterSvsConfiguration);

// SVs that don't match the standard sv-X pattern; we deploy those always, independently of DSO_SIZE
export const configuredExtraSvs: string[] = allConfiguredSvs.filter(k => !k.match(/^sv(-\d+)?$/));

export const configForSv = (svName: string): SingleSvConfiguration => {
  return clusterSvsConfiguration[svName];
};

export const allSvsConfiguration: SingleSvConfiguration[] = allConfiguredSvs.map(sv => {
  const svConfig = configForSv(sv);
  void pulumi.log.debug(
    `Loaded ${sv} config ${util.inspect(svConfig, {
      depth: null,
      maxStringLength: null,
    })}`
  );
  return svConfig;
});
