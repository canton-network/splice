// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import * as k8s from '@pulumi/kubernetes';
import * as pulumi from '@pulumi/pulumi';
import {
  ChartValues,
  CLUSTER_HOSTNAME,
  CnChartVersion,
  DomainMigrationIndex,
  ExactNamespace,
  HELM_CHART_TIMEOUT_SEC,
  getAdditionalJvmOptions,
  getApiAudience,
  appsKubernetesScheduling,
  installSpliceHelmChart,
  type Auth0Config,
  type InstalledHelmChart,
  type SpliceCustomResourceOptions,
} from '@canton-network/splice-pulumi-common';
import { SingleDSyncNodeConfiguration } from '@canton-network/splice-pulumi-common-sv';
import { Postgres } from '@canton-network/splice-pulumi-common/src/postgres';

// Installs the dSync operator app of a dsync node. It talks to the sequencer of the node, which the sv-canton stack
// installs in the same namespace, and stores its state in a database of the participant's Postgres instance.
export function installSyncOperator(
  xns: ExactNamespace,
  syncOperator: SingleDSyncNodeConfiguration['syncOperator'],
  version: CnChartVersion,
  migrationId: DomainMigrationIndex,
  auth0: Auth0Config,
  db: Postgres,
  opts?: SpliceCustomResourceOptions
): InstalledHelmChart {
  const values: ChartValues = {
    synchronizers: {
      current: {
        sequencerAddress: `global-domain-${migrationId}-sequencer`,
        mediatorAddress: `global-domain-${migrationId}-mediator`,
      },
    },
    auth: {
      audience: getApiAudience('syncOperatorApi', xns.logicalName),
      jwksUrl: `https://${auth0.auth0Domain}/.well-known/jwks.json`,
    },
    persistence: {
      host: db.address,
      secretName: db.secretName,
      postgresName: db.instanceName,
    },
    metrics: {
      enable: true,
    },
    additionalEnvVars: syncOperator?.additionalEnvVars ?? [],
    additionalJvmOptions: getAdditionalJvmOptions(syncOperator?.additionalJvmOptions),
    resources: syncOperator?.resources,
  };
  return installSpliceHelmChart(
    xns,
    'sync-operator',
    'splice-sync-operator',
    values,
    version,
    {
      ...(opts ?? {}),
      dependsOn: [...(opts?.dependsOn ?? []), db],
    },
    true,
    appsKubernetesScheduling,
    HELM_CHART_TIMEOUT_SEC,
    // The operator only becomes ready once the dsync has been bootstrapped (the sequencer is initialized, traffic control is
    // on, ...), which happens after this stack is deployed, see build-tools/bootstrap-dsync.sc.
    true
  );
}

// Exposes the API of the operator through the istio ingress gateway at sync-operator.<node>.<cluster hostname>.
// The certificate and the loopback of the cluster already cover *.<node>.<cluster hostname> for all dsync nodes.
export function installSyncOperatorIngress(
  xns: ExactNamespace,
  dependsOn: pulumi.Resource[]
): k8s.apiextensions.CustomResource {
  const port = 5016;
  const prefix = '/api/syncoperator/';
  return new k8s.apiextensions.CustomResource(
    `sync-operator-${xns.logicalName}`,
    {
      apiVersion: 'networking.istio.io/v1alpha3',
      kind: 'VirtualService',
      metadata: {
        name: `sync-operator-${xns.logicalName}`,
        namespace: xns.ns.metadata.name,
      },
      spec: {
        hosts: [`sync-operator.${xns.logicalName}.${CLUSTER_HOSTNAME}`],
        gateways: ['cluster-ingress/cn-http-gateway'],
        http: [
          {
            match: [
              { port: 443, uri: { prefix } },
              { port: 80, uri: { prefix } },
            ],
            route: [
              {
                destination: {
                  port: { number: port },
                  host: `sync-operator-app.${xns.logicalName}.svc.cluster.local`,
                },
              },
            ],
          },
        ],
      },
    },
    { dependsOn: [xns.ns, ...dependsOn] }
  );
}
