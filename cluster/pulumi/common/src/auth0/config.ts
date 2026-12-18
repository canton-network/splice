// Copyright © Splice contributors
import { z } from 'zod';

import { clusterYamlConfig } from '../config/config';

const AudienceConfigSchema = z.union([
  z.strictObject({
    type: z.literal('namespaced-managed'),
  }),
  z.strictObject({
    type: z.literal('unmanaged'),
    audience: z.string(),
  }),
]);

const Auth0ConfigSchema = z.strictObject({
  audiences: z.strictObject({
    ledgerApi: AudienceConfigSchema,
    validatorApi: AudienceConfigSchema,
    svAppApi: AudienceConfigSchema,
  }),
});

const Auth0RootConfigSchema = z.object({
  auth0: Auth0ConfigSchema,
});

export type Auth0RootConfig = z.infer<typeof Auth0RootConfigSchema>;

export const auth0Config = Auth0RootConfigSchema.parse(clusterYamlConfig).auth0;
