// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import { K8sResourceSchema } from '@canton-network/splice-pulumi-common';
import { clusterYamlConfig } from '@canton-network/splice-pulumi-common/src/config/config';
import { merge } from 'lodash';
import { z } from 'zod';

export const StackConfigSchema = z.object({
  parallelism: z.number().optional(),
  retryMaxBackoffDurationSeconds: z.number().int().positive(),
  resources: K8sResourceSchema,
});

const ProjectFilterSchema = z.union([
  z.literal('canton-network'),
  z.literal('gha'),
  z.literal('infra'),
  z.literal('observability'),
  z.literal('multi-validator'),
  z.literal('splitwell'),
  z.literal('sv-canton'),
  z.literal('sv-runbook'),
  // 'validators' would be a better name here, but for the sake of consistency
  // the name of the actual Pulumi project is used.
  z.literal('validator-runbook'),
  z.literal('validator1'),
  z.literal('sv'),
]);

export type ProjectFilter = z.infer<typeof ProjectFilterSchema>;

export const DeploymentConfigSchema = z.object({
  pulumiStacks: z.record(z.string(), StackConfigSchema.partial()).and(
    z.object({
      default: StackConfigSchema,
    })
  ),
  deployment: z.object({
    projectsToDeploy: z.array(ProjectFilterSchema).transform(arr => new Set(arr)),
  }),
});

export type Config = z.infer<typeof DeploymentConfigSchema>;
export type StackConfig = z.infer<typeof StackConfigSchema>;

const fullConfig = DeploymentConfigSchema.parse(clusterYamlConfig);
export const deploymentConf = fullConfig.deployment;

export const PulumiOperatorGracePeriod = 1800;

export const configForStack = (stackName: string): StackConfig => {
  return merge({}, fullConfig.pulumiStacks.default, fullConfig.pulumiStacks[stackName]);
};
