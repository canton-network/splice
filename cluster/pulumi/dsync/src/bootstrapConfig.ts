// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import * as k8s from '@pulumi/kubernetes';
import * as fs from 'fs';
import * as path from 'path';
import {
  DomainMigrationIndex,
  ExactNamespace,
  SPLICE_ROOT,
} from '@canton-network/splice-pulumi-common';

// Ports of the canton nodes in the pods, the same as the ones bootstrap-dsync.py forwards.
const MEDIATOR_ADMIN_API_PORT = 5007;
const SEQUENCER_PUBLIC_API_PORT = 5008;
const SEQUENCER_ADMIN_API_PORT = 5009;
const PARTICIPANT_ADMIN_API_PORT = 5002;
const PARTICIPANT_LEDGER_API_PORT = 5001;

export const bootstrapConsoleConfigFile = 'console.conf';
export const bootstrapScriptFile = 'bootstrap-dsync.sc';

// The name the script gives the nodes, which determines their identities. The i-th node (1-based) of the dsync
// is sequencer<i>, mediator<i> and participant<i>.
export function bootstrapNodeIndex(nodeNames: string[], nodeName: string): number {
  const index = [...nodeNames].sort().indexOf(nodeName);
  if (index < 0) {
    throw new Error(`${nodeName} is not one of the dsync nodes ${nodeNames}`);
  }
  return index + 1;
}

// The in-cluster equivalent of build-tools/local-dsync.conf: the nodes are reached through their services, in the
// namespace of each node (named like the node). The admin API tokens of the participants are not part of it, they
// are added in a separate file by the job, as they are only fetched when it runs.
export function renderBootstrapConsoleConfig(
  nodeNames: string[],
  migrationId: DomainMigrationIndex
): string {
  const sorted = [...nodeNames].sort();
  const nodes = (render: (i: number, namespace: string) => string) =>
    sorted.map((namespace, idx) => render(idx + 1, namespace)).join('');
  return `canton {
  remote-mediators {
${nodes(
  (i, ns) => `    mediator${i} {
      admin-api {
        port = ${MEDIATOR_ADMIN_API_PORT}
        address = "global-domain-${migrationId}-mediator.${ns}"
      }
    }
`
)}  }
  remote-sequencers {
${nodes(
  (i, ns) => `    sequencer${i} {
      public-api {
        port = ${SEQUENCER_PUBLIC_API_PORT}
        address = "global-domain-${migrationId}-sequencer.${ns}"
      }
      admin-api {
        port = ${SEQUENCER_ADMIN_API_PORT}
        address = "global-domain-${migrationId}-sequencer.${ns}"
      }
    }
`
)}    # The sequencer of the namespace of the node using it. The nodes resolve this name themselves, so it must not
    # be qualified with a namespace.
    ownsequencer {
      public-api {
        port = ${SEQUENCER_PUBLIC_API_PORT}
        address = "global-domain-${migrationId}-sequencer"
      }
      admin-api {
        port = ${SEQUENCER_ADMIN_API_PORT}
        address = "global-domain-${migrationId}-sequencer"
      }
    }
  }
  remote-participants {
${nodes(
  (i, ns) => `    participant${i} {
      admin-api {
        port = ${PARTICIPANT_ADMIN_API_PORT}
        address = "participant.${ns}"
      }
      ledger-api {
        port = ${PARTICIPANT_LEDGER_API_PORT}
        address = "participant.${ns}"
      }
    }
`
)}  }
}
`;
}

// The console config and the bootstrap script, to be mounted by the bootstrap job.
export function installBootstrapConfigMap(
  xns: ExactNamespace,
  nodeNames: string[],
  migrationId: DomainMigrationIndex
): k8s.core.v1.ConfigMap {
  return new k8s.core.v1.ConfigMap(
    `${xns.logicalName}-dsync-bootstrap-${migrationId}`,
    {
      metadata: {
        name: `dsync-bootstrap-${migrationId}`,
        namespace: xns.ns.metadata.name,
      },
      data: {
        [bootstrapConsoleConfigFile]: renderBootstrapConsoleConfig(nodeNames, migrationId),
        [bootstrapScriptFile]: fs.readFileSync(
          path.join(SPLICE_ROOT, 'build-tools', 'bootstrap-dsync.sc'),
          'utf8'
        ),
      },
    },
    { dependsOn: xns.ns }
  );
}
