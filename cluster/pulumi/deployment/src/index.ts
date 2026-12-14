// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import { DecentralizedSynchronizerUpgradeConfig } from '@canton-network/splice-pulumi-common';
import { gitRepoForRef } from '@canton-network/splice-pulumi-common/src/operator/flux-source';
import { createEnvRefs } from '@canton-network/splice-pulumi-common/src/operator/stack';
import { core } from '@pulumi/kubernetes';

import { spliceEnvConfig } from '../../common/src/config/envConfig';
import { getDSyncStacksFromMainReference, installDSyncStacks } from './stacks/dsync';
import { getGithubActionsStackFromMainReference, installGithubActionsStack } from './stacks/gha';
import {
  getMigrationSpecificStacksFromMainReference,
  installMigrationSpecificStacks,
} from './stacks/migration';
import { getSpliceStacksFromMainReference, installSpliceStacks } from './stacks/splice';
import { installAllValidatorStacks } from './stacks/validators';

if (!DecentralizedSynchronizerUpgradeConfig.active.releaseReference) {
  throw new Error('No release reference found for active migration');
}

const namespace = 'operator';
const envRefs = createEnvRefs('deployment-env', 'operator');
const mainReference = DecentralizedSynchronizerUpgradeConfig.active.releaseReference;
const allMainRefStacks = [
  ...getSpliceStacksFromMainReference(),
  ...getMigrationSpecificStacksFromMainReference(),
  ...getGithubActionsStackFromMainReference(),
  ...getDSyncStacksFromMainReference(),
];
const mainStackReference = gitRepoForRef('active', mainReference, allMainRefStacks);
const credentialsSecret = new core.v1.Secret('gke-credentials', {
  metadata: {
    name: 'gke-credentials',
    namespace: namespace,
  },
  type: 'Opaque',
  stringData: {
    googleCredentials: spliceEnvConfig.requireEnv('GOOGLE_CREDENTIALS'),
  },
});

installSpliceStacks(mainStackReference, envRefs, namespace, credentialsSecret);
installMigrationSpecificStacks(mainStackReference, envRefs, namespace, credentialsSecret);
installAllValidatorStacks(mainStackReference, envRefs, namespace, credentialsSecret);
installGithubActionsStack(mainStackReference, envRefs, namespace, credentialsSecret);
installDSyncStacks(mainStackReference, envRefs, namespace, credentialsSecret);
