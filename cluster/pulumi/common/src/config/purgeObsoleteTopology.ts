// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';

export const PurgeObsoleteTopologyConfigSchema = z
  .object({
    enabled: z.boolean().default(false),
    // the following default to Canton's defaults if not specified
    chunkSize: z.number().int().positive().optional(),
    cron: z.string().optional(),
    maxDuration: z.string().optional(),
  })
  .prefault({}); // the whole section defaults to disabled and Canton's defaults if not specified

export type PurgeObsoleteTopologyConfig = z.infer<typeof PurgeObsoleteTopologyConfigSchema>;

/**
 * Returns the Canton config enabling the purge of obsolete topology for the participant called
 * `participantName`, or undefined if the purge is not enabled.
 */
export function renderPurgeObsoleteTopologyCantonConfig(
  config: PurgeObsoleteTopologyConfig,
  participantName: string
): string | undefined {
  if (!config.enabled) {
    return undefined;
  } else {
    function* generateConfigLines(): Generator<string> {
      yield `canton.participants.${participantName}.parameters.lsu.purge-obsolete-topology {`;
      if (config.chunkSize !== undefined) {
        yield `  chunk-size = ${config.chunkSize}`;
      }
      if (config.cron !== undefined) {
        yield `  cron = ${JSON.stringify(config.cron)}`;
      }
      if (config.maxDuration !== undefined) {
        yield `  max-duration = ${JSON.stringify(config.maxDuration)}`;
      }
      yield '}\n';
    }
    return Array.from(generateConfigLines()).join('\n');
  }
}
