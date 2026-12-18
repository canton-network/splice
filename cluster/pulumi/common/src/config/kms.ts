// Copyright © Splice contributors
import { z } from 'zod';

import { GcpProject, GcpZone } from './gcpConfig';

export const KmsConfigSchema = z.object({
  type: z.string().default('gcp'),
  locationId: z.string().default(GcpZone!),
  projectId: z.string().default(GcpProject),
  // The keyring must already exist; create it manually if necessary.
  keyRingId: z.string(),
});

export type KmsConfig = z.infer<typeof KmsConfigSchema>;
