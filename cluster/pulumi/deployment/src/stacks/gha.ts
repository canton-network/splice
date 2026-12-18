// Copyright © Splice contributors
import * as k8s from '@pulumi/kubernetes';
import { CLUSTER_BASENAME } from '@canton-network/splice-pulumi-common';
import { deploymentConf } from '@canton-network/splice-pulumi-common/src/operator/config';
import {
  GitFluxRef,
  StackFromRef,
} from '@canton-network/splice-pulumi-common/src/operator/flux-source';
import { createStackCR, EnvRefs } from '@canton-network/splice-pulumi-common/src/operator/stack';

export function getGithubActionsStackFromMainReference(): Array<StackFromRef> {
  if (deploymentConf.projectsToDeploy.has('gha')) {
    return [{ project: 'gha', stack: `gha.${CLUSTER_BASENAME}` }];
  } else {
    return [];
  }
}

export function installGithubActionsStack(
  reference: GitFluxRef,
  envRefs: EnvRefs,
  namespace: string,
  gcpSecret: k8s.core.v1.Secret
): void {
  if (deploymentConf.projectsToDeploy.has('gha')) {
    createStackCR('gha', 'gha', namespace, reference, envRefs, gcpSecret);
  }
}
