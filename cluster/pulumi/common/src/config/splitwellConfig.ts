// Copyright © Splice contributors
import { ValidatorNodeConfigSchema } from '@canton-network/splice-pulumi-common-validator';
import { z } from 'zod';

import { clusterSubConfig } from './config';

export const SplitwellConfigSchema = z
  .object({
    maxDarVersion: z.string().optional(),
  })
  .optional()
  .and(ValidatorNodeConfigSchema);

export type Config = z.infer<typeof SplitwellConfigSchema>;

export const splitwellConfig = SplitwellConfigSchema.parse(clusterSubConfig('splitwell'));
