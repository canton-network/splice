// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import { expect, test } from '@jest/globals';

import { parseMemoryBytes, tunedSettingsForMemory } from './postgresTuning';

test('parses kubernetes memory quantities', () => {
  expect(parseMemoryBytes('12Gi')).toBe(12 * 1024 ** 3);
  expect(parseMemoryBytes('512Mi')).toBe(512 * 1024 ** 2);
  expect(parseMemoryBytes('2G')).toBe(2e9);
  expect(parseMemoryBytes('1048576')).toBe(1048576);
  expect(() => parseMemoryBytes('lots')).toThrow();
});

test('tunes settings for a 12Gi limit and 1000 connections', () => {
  expect(tunedSettingsForMemory('12Gi', 1000)).toMatchObject({
    shared_buffers: '3072MB',
    effective_cache_size: '8192MB',
    work_mem: '9MB',
    maintenance_work_mem: '512MB',
    wal_buffers: '64MB',
  });
});

test('scales with the memory limit and clamps work_mem, maintenance_work_mem and wal_buffers', () => {
  expect(tunedSettingsForMemory('2Gi', 1000)).toMatchObject({
    shared_buffers: '512MB',
    work_mem: '4MB',
    maintenance_work_mem: '85MB',
    wal_buffers: '16MB',
  });
  expect(tunedSettingsForMemory('128Gi', 100)).toMatchObject({
    shared_buffers: '32768MB',
    work_mem: '64MB',
    maintenance_work_mem: '2048MB',
    wal_buffers: '64MB',
  });
});
