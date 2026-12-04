// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';

import { clusterYamlConfig } from './config';

// Only the names: the full configuration of the nodes is parsed in common-sv.
const DSyncNamesSchema = z.object({
  dsyncs: z
    .record(z.string(), z.object({ nodes: z.record(z.string(), z.unknown()).default({}) }))
    .optional(),
});

// The full name of a dsync node, used for its namespace and stack name. nodeName is the key under `nodes` in the yaml.
export const fullDSyncNodeName = (dsyncName: string, nodeName: string): string =>
  `${dsyncName}-${nodeName}`;

// Maps the full name of every dsync node in the cluster config to the name of its dsync.
// Full node names are used for namespaces and stack names, so they must be unique across all dsyncs.
export const dsyncNameByNodeName: ReadonlyMap<string, string> = (() => {
  const result = new Map<string, string>();
  for (const [dsyncName, dsync] of Object.entries(
    DSyncNamesSchema.parse(clusterYamlConfig).dsyncs ?? {}
  )) {
    for (const nodeName of Object.keys(dsync.nodes)) {
      const fullName = fullDSyncNodeName(dsyncName, nodeName);
      const existing = result.get(fullName);
      if (existing !== undefined) {
        throw new Error(
          `dsync node name ${fullName} is used in both dsync ${existing} and dsync ${dsyncName}`
        );
      }
      result.set(fullName, dsyncName);
    }
  }
  return result;
})();
