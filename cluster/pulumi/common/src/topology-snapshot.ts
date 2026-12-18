// Copyright © Splice contributors
import { TopologySnapshotSchema } from '@canton-network/splice-pulumi-common-sv';
import { z } from 'zod';

import { bootstrapBucket, BucketConfig } from './buckets';

export async function topologySnapshotConfig(
  configuration: z.infer<typeof TopologySnapshotSchema>,
  prefix: string
): Promise<BucketConfig> {
  const bucketSpec = await bootstrapBucket(
    configuration.projectId,
    configuration.bucketName,
    configuration.bucketSaKeySecret,
    true
  );
  return {
    backupInterval: configuration.backupInterval,
    location: { bucket: bucketSpec, prefix: prefix },
  };
}
