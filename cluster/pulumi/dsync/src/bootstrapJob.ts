// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import * as k8s from '@pulumi/kubernetes';
import * as pulumi from '@pulumi/pulumi';
import * as path from 'path';
import {
  appsKubernetesScheduling,
  chartPath,
  CnChartVersion,
  DOCKER_REPO,
  DomainMigrationIndex,
  ExactNamespace,
  imagePullPolicy,
  loadYamlFromFile,
} from '@canton-network/splice-pulumi-common';

import {
  bootstrapConsoleConfigFile,
  bootstrapNodeIndex,
  bootstrapScriptFile,
} from './bootstrapConfig';

// The image tag of the canton and splice-debug images of the version, the same that the helm charts of that version use.
function imageTag(version: CnChartVersion): string {
  if (version.type === 'remote') {
    return version.version;
  }
  return loadYamlFromFile(path.join(chartPath('splice-global-domain', version), 'Chart.yaml'))
    .appVersion;
}

// Writes the admin API tokens of the participants to a HOCON file for the console, from the credentials in the
// secrets mounted at /secrets/<i>: a fixed token if the secret has one, else one fetched from Auth0 with the client
// credentials, like bootstrap-dsync.py does.
const fetchTokensScript = (numNodes: number) => `
set -eu
out=/tokens/tokens.conf
: > "$out"
for i in $(seq 1 ${numNodes}); do
  d=/secrets/$i
  if [ -f "$d/token" ]; then
    token=$(cat "$d/token")
  else
    url=$(sed 's#/.well-known/openid-configuration#/oauth/token#' "$d/url")
    token=$(jq -n \\
        --arg client_id "$(cat "$d/client-id")" \\
        --arg client_secret "$(cat "$d/client-secret")" \\
        --arg audience "$(cat "$d/audience")" \\
        '{client_id: $client_id, client_secret: $client_secret, audience: $audience, grant_type: "client_credentials"}' |
      curl -sSf --max-time 30 -X POST -H 'Content-Type: application/json' -d @- "$url" |
      jq -er .access_token)
  fi
  printf 'canton.remote-participants.participant%s.admin-api-token = "%s"\\n' "$i" "$token" >> "$out"
  echo "Got the admin API token for participant $i"
done
`;

// Runs the bootstrap script in the cluster. The script is idempotent and waits for the nodes itself, so the job
// can be installed at any time, and is retried if it fails. Pulumi does not wait for it to complete.
export function installBootstrapJob(
  xns: ExactNamespace,
  nodeNames: string[],
  migrationId: DomainMigrationIndex,
  version: CnChartVersion,
  adminApiSecretName: (nodeName: string) => string,
  configMap: k8s.core.v1.ConfigMap,
  dependsOn: pulumi.Input<pulumi.Resource>[]
): k8s.batch.v1.Job {
  const sorted = [...nodeNames].sort();
  const tag = imageTag(version);
  const secretVolumes = sorted.map(nodeName => ({
    name: `admin-api-${bootstrapNodeIndex(sorted, nodeName)}`,
    secret: { secretName: adminApiSecretName(nodeName) },
  }));
  return new k8s.batch.v1.Job(
    `${xns.logicalName}-dsync-bootstrap-${migrationId}`,
    {
      metadata: {
        name: `dsync-bootstrap-${migrationId}`,
        namespace: xns.ns.metadata.name,
        annotations: { 'pulumi.com/skipAwait': 'true' },
      },
      spec: {
        backoffLimit: 3,
        ttlSecondsAfterFinished: 7 * 24 * 60 * 60,
        template: {
          spec: {
            restartPolicy: 'Never',
            ...appsKubernetesScheduling,
            initContainers: [
              {
                name: 'fetch-admin-api-tokens',
                image: `${DOCKER_REPO}/splice-debug:${tag}`,
                ...imagePullPolicy,
                command: ['bash', '-c', fetchTokensScript(sorted.length)],
                volumeMounts: [
                  { name: 'tokens', mountPath: '/tokens' },
                  ...secretVolumes.map((v, idx) => ({
                    name: v.name,
                    mountPath: `/secrets/${idx + 1}`,
                    readOnly: true,
                  })),
                ],
              },
            ],
            containers: [
              {
                name: 'bootstrap-dsync',
                image: `${DOCKER_REPO}/canton:${tag}`,
                ...imagePullPolicy,
                command: [
                  '/app/bin/canton',
                  'run',
                  '--no-tty',
                  '--config',
                  `/config/${bootstrapConsoleConfigFile}`,
                  '--config',
                  '/tokens/tokens.conf',
                  `/config/${bootstrapScriptFile}`,
                ],
                env: [
                  { name: 'DSYNC_EXCHANGE_DIR', value: '/exchange' },
                  { name: 'DSYNC_SERIAL', value: migrationId.toString() },
                ],
                volumeMounts: [
                  { name: 'config', mountPath: '/config', readOnly: true },
                  { name: 'tokens', mountPath: '/tokens', readOnly: true },
                  { name: 'exchange', mountPath: '/exchange' },
                ],
              },
            ],
            volumes: [
              { name: 'config', configMap: { name: configMap.metadata.name } },
              { name: 'tokens', emptyDir: {} },
              { name: 'exchange', emptyDir: {} },
              ...secretVolumes,
            ],
          },
        },
      },
    },
    { dependsOn: [...dependsOn, configMap] }
  );
}
