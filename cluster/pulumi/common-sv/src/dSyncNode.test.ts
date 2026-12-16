// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import { describe, expect, test } from '@jest/globals';

/*eslint no-process-env: "off"*/
// use the mock cluster's environment, as `make cluster/pulumi/test` does for dump-config
process.env.CN_PULUMI_LOAD_ENV_CONFIG_FILE = 'true';
process.env.GCP_CLUSTER_BASENAME = 'mock';
// Force this to the splice deployment dir as mock is always in there.
process.env.DEPLOYMENT_DIR = `${process.env.SPLICE_ROOT}/cluster/deployment`;

const migration = {
  frozenMigrationId: 1,
  active: { id: 1, version: '0.5.0' },
  upgrade: { id: 2, version: '0.5.1' },
};
const lsu = {
  topologyFreezeTime: '2027-01-10T10:00:00Z',
  upgradeTime: '2027-01-10T12:00:00Z',
  protocolVersion: 35,
};

// imported here so the environment above is in place when the config modules load
const parse = async (dsync: object) => (await import('./dSyncNode')).DSyncSchema.safeParse(dsync);

describe('dsync config', () => {
  test('an LSU to the upgrade migration', async () => {
    const result = await parse({ migration, lsu });
    expect(result.error).toBeUndefined();
    expect(result.data?.lsu).toEqual({ ...lsu, protocolVersion: '35' });
    expect(result.data?.migrationConfig.upgrade?.id).toBe(2);
  });

  test('LSU times as YAML loads them unquoted', async () => {
    const result = await parse({
      migration,
      lsu: {
        ...lsu,
        topologyFreezeTime: new Date(lsu.topologyFreezeTime),
        upgradeTime: new Date(lsu.upgradeTime),
      },
    });
    expect(result.error).toBeUndefined();
    expect(result.data?.lsu?.topologyFreezeTime).toBe('2027-01-10T10:00:00.000Z');
    expect(result.data?.lsu?.upgradeTime).toBe('2027-01-10T12:00:00.000Z');
  });

  test('no LSU', async () => {
    const result = await parse({ migration });
    expect(result.error).toBeUndefined();
    expect(result.data?.lsu).toBeUndefined();
  });

  test('an LSU without an upgrade migration is rejected', async () => {
    const result = await parse({ migration: { ...migration, upgrade: undefined }, lsu });
    expect(result.error?.issues.map(i => i.path)).toEqual([['lsu']]);
  });

  test('an LSU with the topology freeze after the upgrade is rejected', async () => {
    const result = await parse({
      migration,
      lsu: { ...lsu, topologyFreezeTime: '2027-01-10T13:00:00Z' },
    });
    expect(result.success).toBe(false);
  });

  test('an LSU time that is not an ISO timestamp is rejected', async () => {
    const result = await parse({ migration, lsu: { ...lsu, upgradeTime: 'tomorrow' } });
    expect(result.error?.issues.map(i => i.path)).toEqual([['lsu', 'upgradeTime']]);
  });

  test('legacy and additionalLegacy keep older nodes running', async () => {
    const result = await parse({
      migration: {
        frozenMigrationId: 1,
        additionalLegacy: [{ id: 1, version: '0.5.0' }],
        legacy: { id: 2, version: '0.5.0' },
        active: { id: 3, version: '0.5.1' },
      },
    });
    expect(result.error).toBeUndefined();
    expect(result.data?.migrationConfig.runningMigrations().map(m => m.id)).toEqual([3, 2, 1]);
  });
});
