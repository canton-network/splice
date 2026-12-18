// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import * as k8s from '@pulumi/kubernetes';
import * as pulumi from '@pulumi/pulumi';
import {
  CACHE_GHCR,
  commandScriptPath,
  DockerConfig,
  HELM_MAX_HISTORY_SIZE,
  infraKubernetesScheduling,
} from '@canton-network/splice-pulumi-common';
import { local } from '@pulumi/command';
import { Namespace } from '@pulumi/kubernetes/core/v1';

import { ghaConfig } from './config';

// Helm installs the CRDs from the chart's crds/ directory only once and never upgrades them, so
// we apply the CRDs of the configured version ourselves. They are cluster-scoped and shared by
// the controllers of all repos.
export function updateControllerCrds(): pulumi.Resource {
  const path = commandScriptPath('cluster/pulumi/gha/gha-runner-crd-update.sh');
  return new local.Command(`update-gha-runner-crd-${ghaConfig.runnerScaleSetVersion}`, {
    create: `bash ${path} ${ghaConfig.runnerScaleSetVersion}`,
  });
}

export function installController(
  repo: string,
  runnersNamespaceName: string,
  crdUpdate: pulumi.Resource
): k8s.helm.v3.Release {
  const controllerNamespaceName = `gha-runner-controller-${repo}`;
  const controllerNamespace = new Namespace(controllerNamespaceName, {
    metadata: {
      name: controllerNamespaceName,
    },
  });

  const imagePullSecret = DockerConfig.getConfig().createImagePullSecret(
    controllerNamespaceName,
    'docker-reg-cred',
    [controllerNamespace]
  );

  const releaseName = repo == 'splice' ? 'gha-runner-scale-set-controller-splice' : `ssc-${repo}`;
  return new k8s.helm.v3.Release(
    releaseName,
    {
      chart:
        'oci://ghcr.io/actions/actions-runner-controller-charts/gha-runner-scale-set-controller',
      version: ghaConfig.runnerScaleSetVersion,
      namespace: controllerNamespace.metadata.name,
      values: {
        ...infraKubernetesScheduling,
        maxHistory: HELM_MAX_HISTORY_SIZE,
        image: {
          repository: `${CACHE_GHCR}/actions/gha-runner-scale-set-controller`,
        },
        imagePullSecrets: [{ name: imagePullSecret.metadata.name }],
        flags: {
          logFormat: 'json',
          watchSingleNamespace: runnersNamespaceName,
        },
      },
    },
    // the CRDs must match the version before the new controller starts
    { dependsOn: [imagePullSecret, crdUpdate] }
  );
}
