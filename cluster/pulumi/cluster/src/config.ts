// Copyright © Splice contributors
import { clusterSubConfig } from '@canton-network/splice-pulumi-common/src/config/config';
import { z } from 'zod';

const GkeNodePoolConfigSchema = z.object({
  minNodes: z.number(),
  maxNodes: z.number(),
  nodeType: z.string(),
  bootDiskSizeGb: z.number().optional(),
  zones: z.literal('*').or(z.array(z.string())).optional(),
  labels: z.record(z.string(), z.string()).optional(),
  priority: z.number().optional(),
});

const GkeClusterConfigSchema = z.object({
  nodePools: z.object({
    infra: GkeNodePoolConfigSchema,
    additionalInfra: z.array(GkeNodePoolConfigSchema).default([]),
    apps: GkeNodePoolConfigSchema,
    additionalApps: z.array(GkeNodePoolConfigSchema).default([]),
  }),
});

export type GkeClusterConfig = z.infer<typeof GkeClusterConfigSchema>;
export type GkeNodePoolConfig = z.infer<typeof GkeNodePoolConfigSchema>;

export const gkeClusterConfig: GkeClusterConfig = GkeClusterConfigSchema.parse(
  clusterSubConfig('cluster')
);
