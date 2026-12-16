// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import * as pulumi from '@pulumi/pulumi';
import { beforeAll, describe, expect, test } from '@jest/globals';

/*eslint no-process-env: "off"*/
// use the mock cluster's environment, as `make cluster/pulumi/test` does for dump-config
process.env.CN_PULUMI_LOAD_ENV_CONFIG_FILE = 'true';
process.env.GCP_CLUSTER_BASENAME = 'mock';
// Force this to the splice deployment dir as mock is always in there.
process.env.DEPLOYMENT_DIR = `${process.env.SPLICE_ROOT}/cluster/deployment`;

const lsu = {
  topologyFreezeTime: '2027-01-10T10:00:00Z',
  upgradeTime: '2027-01-10T12:00:00Z',
  protocolVersion: '35',
};

// imported here so the environment above is in place when the config modules load
async function values(migration: object, withLsu: boolean) {
  const {
    CLUSTER_HOSTNAME,
    DecentralizedSynchronizerMigrationConfig,
    SynchronizerMigrationSchema,
  } = await import('@canton-network/splice-pulumi-common');
  const { syncOperatorSynchronizerValues } = await import('./syncOperator');
  return {
    hostname: CLUSTER_HOSTNAME,
    values: syncOperatorSynchronizerValues(
      new DecentralizedSynchronizerMigrationConfig(
        SynchronizerMigrationSchema.parse({ frozenMigrationId: 1, ...migration })
      ),
      withLsu ? lsu : undefined,
      'dsync1-node1'
    ),
  };
}

const migrationInfo = (id: number) => ({ id, version: '0.5.0' });
const node = (id: number, hostname: string) => ({
  sequencerAddress: `global-domain-${id}-sequencer`,
  mediatorAddress: `global-domain-${id}-mediator`,
  sequencerPublicUrl: `https://sequencer-${id}.dsync1-node1.${hostname}`,
  serial: id,
});

describe('sync operator synchronizer values', () => {
  beforeAll(async () => {
    // modules it imports call pulumi functions when they load
    await pulumi.runtime.setMocks({
      newResource: args => ({ id: `${args.name}_id`, state: args.inputs }),
      call: () => ({}),
    });
  });

  test('only the active migration', async () => {
    const { hostname, values: v } = await values({ active: migrationInfo(1) }, false);
    expect(v).toEqual({ synchronizers: { current: node(1, hostname) } });
  });

  test('the upgrade migration as successor, and the LSU to it', async () => {
    const { hostname, values: v } = await values(
      { active: migrationInfo(1), upgrade: migrationInfo(2) },
      true
    );
    expect(v).toEqual({
      synchronizers: { current: node(1, hostname), successor: node(2, hostname) },
      lsu: {
        topologyFreezeTime: lsu.topologyFreezeTime,
        upgradeTime: lsu.upgradeTime,
        newPhysicalSynchronizerSerial: 2,
        newPhysicalSynchronizerProtocolVersion: '35',
      },
    });
  });

  test('after LSUs: the legacy migration, but not the additionalLegacy ones', async () => {
    const { hostname, values: v } = await values(
      { additionalLegacy: [migrationInfo(1)], legacy: migrationInfo(2), active: migrationInfo(3) },
      false
    );
    expect(v).toEqual({
      synchronizers: { current: node(3, hostname), legacy: node(2, hostname) },
    });
  });
});
