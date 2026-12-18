// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

const memoryUnits: Record<string, number> = {
  '': 1,
  k: 1e3,
  M: 1e6,
  G: 1e9,
  T: 1e12,
  Ki: 1024,
  Mi: 1024 ** 2,
  Gi: 1024 ** 3,
  Ti: 1024 ** 4,
};

// Parses a Kubernetes memory quantity such as `12Gi` or `8000M` into bytes.
export function parseMemoryBytes(quantity: string): number {
  const match = /^(\d+(?:\.\d+)?)([A-Za-z]*)$/.exec(quantity.trim());
  const unit = match ? memoryUnits[match[2]] : undefined;
  if (!match || unit === undefined) {
    throw new Error(`Unsupported memory quantity: ${quantity}`);
  }
  return Math.floor(parseFloat(match[1]) * unit);
}

// Postgres settings derived from the container memory limit, following the usual rules of thumb:
// shared_buffers ~25% of memory, effective_cache_size ~2/3, and work_mem sized so that
// `maxConnections` concurrent sorts would still fit in the memory not used by shared_buffers.
// The I/O settings assume SSD-backed storage.
export function tunedSettingsForMemory(
  memoryLimit: string,
  maxConnections: number
): Record<string, string> {
  const totalMb = Math.floor(parseMemoryBytes(memoryLimit) / 1024 ** 2);
  const sharedBuffersMb = Math.floor(totalMb / 4);
  const workMemMb = Math.min(
    64,
    Math.max(4, Math.floor((totalMb - sharedBuffersMb) / maxConnections))
  );
  return {
    shared_buffers: `${sharedBuffersMb}MB`,
    effective_cache_size: `${Math.floor((totalMb * 2) / 3)}MB`,
    work_mem: `${workMemMb}MB`,
    maintenance_work_mem: `${Math.min(2048, Math.floor(totalMb / 24))}MB`,
    wal_buffers: `${Math.min(64, Math.max(1, Math.floor(sharedBuffersMb / 32)))}MB`,
    random_page_cost: '1.1',
    effective_io_concurrency: '200',
    checkpoint_completion_target: '0.9',
    wal_compression: 'on',
  };
}
