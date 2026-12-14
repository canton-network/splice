// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import { config } from '@canton-network/splice-pulumi-common';

import { installFluentBit } from './fluentBit';
import { installGkeCluster } from './gkeCluster';
import { installNodePools } from './nodePools';
import { installStorageClasses } from './storageClasses';

// eslint-disable-next-line @typescript-eslint/no-floating-promises
(async () => {
  const cluster = installGkeCluster();
  await installNodePools(cluster);
  installStorageClasses();
  // This is an env var instead of reading from config.yaml as we also want to read it from cncluster.
  if (config.envFlag('SELF_HOSTED_FLUENT_BIT')) {
    installFluentBit();
  }
})();
