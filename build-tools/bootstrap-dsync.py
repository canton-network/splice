#!/usr/bin/env python3

# Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
# SPDX-License-Identifier: Apache-2.0

import logging
import subprocess
import sys

import argparse
import signal
from typing import Any, NamedTuple

from kubernetes import client, config  # type: ignore[import-untyped]  # no stubs available
import time
import os
import base64
import requests


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Bootstrap a dedicated sync in the Kubernetes cluster.")
    parser.add_argument("--dsync-name", required=True, help="The name of the dedicated sync to bootstrap.")
    parser.add_argument("--migration-id", type=int, required=True, help="The migration ID of the nodes of the dSync to be bootstrapped, which becomes the serial of its physical synchronizer")
    parser.add_argument("--console-only", action="store_true", help="If set, only the canton console will be started in interactive mode, without running the bootstrap script.")
    return parser.parse_args()

class NodePods(NamedTuple):
    sequencer: client.V1Pod
    mediator: client.V1Pod
    participant: client.V1Pod

def wait_for_pod_to_be_running(pod: Any, namespace: str) -> None:
    api_instance = client.CoreV1Api()
    start_time = time.time()
    while True:
        pod_status = api_instance.read_namespaced_pod_status(pod.metadata.name, namespace)
        if pod_status.status.phase == "Running":
            logging.info(f"Pod '{pod.metadata.name}' in namespace '{namespace}' is running.")
            return
        logging.info(f"Waiting for pod '{pod.metadata.name}' in namespace '{namespace}' to be running...")
        time.sleep(5)
        if time.time() - start_time > 600:
            raise TimeoutError(f"Timed out waiting for pod '{pod.metadata.name}' in namespace '{namespace}' to be running.")

def wait_and_get_node_pods(node_namespace: str, migration_id: int) -> NodePods:
    api_instance = client.CoreV1Api()
    # For every namespace, find the sequencer and mediator pods with the given migration ID, and the participant pod
    sequencers = api_instance.list_namespaced_pod(namespace=node_namespace, label_selector=f"splice-component=sequencer,migration_id={migration_id}")
    mediators = api_instance.list_namespaced_pod(namespace=node_namespace, label_selector=f"splice-component=mediator,migration_id={migration_id}")
    participants = api_instance.list_namespaced_pod(namespace=node_namespace, label_selector="app=participant")
    if not sequencers.items:
        raise RuntimeError(f"No sequencer pod found for node '{node_namespace}' with migration ID '{migration_id}'")
    if not mediators.items:
        raise RuntimeError(f"No mediator pod found for node '{node_namespace}' with migration ID '{migration_id}'")
    if not participants.items:
        raise RuntimeError(f"No participant pod found for node '{node_namespace}'")
    if len(sequencers.items) > 1:
        raise RuntimeError(f"Multiple sequencer pods found for node '{node_namespace}' with migration ID '{migration_id}'")
    if len(mediators.items) > 1:
        raise RuntimeError(f"Multiple mediator pods found for node '{node_namespace}' with migration ID '{migration_id}'")
    if len(participants.items) > 1:
        raise RuntimeError(f"Multiple participant pods found for node '{node_namespace}'")
    sequencer = sequencers.items[0]
    mediator = mediators.items[0]
    participant = participants.items[0]
    wait_for_pod_to_be_running(sequencer, node_namespace)
    wait_for_pod_to_be_running(mediator, node_namespace)
    wait_for_pod_to_be_running(participant, node_namespace)
    return NodePods(sequencer=sequencer, mediator=mediator, participant=participant)

def setup_port_forwarding(pods: list[NodePods]) -> list[subprocess.Popen[bytes]]:
    processes: list[subprocess.Popen[bytes]] = []

    for idx, node_pods in enumerate(pods):
        local_mediator_admin_api = 11001 + (idx+1) * 100
        pod_mediator_admin_api = 5007
        local_sequencer_public_api = 11002 + (idx+1) * 100
        pod_sequencer_public_api = 5008
        local_sequencer_admin_api = 11003 + (idx+1) * 100
        pod_sequencer_admin_api = 5009
        local_participant_admin_api = 11004 + (idx+1) * 100
        pod_participant_admin_api = 5002
        local_participant_ledger_api = 11005 + (idx+1) * 100
        pod_participant_ledger_api = 5001

        mediator_process = subprocess.Popen(
            ["kubectl", "port-forward", f"pod/{node_pods.mediator.metadata.name}", f"{local_mediator_admin_api}:{pod_mediator_admin_api}", "-n", node_pods.mediator.metadata.namespace],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            preexec_fn=os.setsid
        )
        processes.append(mediator_process)
        logging.info(f"Port forwarding set up for mediator pod '{node_pods.mediator.metadata.name}' on port {local_mediator_admin_api} (admin API)")

        sequencer_process = subprocess.Popen(
            ["kubectl", "port-forward", f"pod/{node_pods.sequencer.metadata.name}", f"{local_sequencer_public_api}:{pod_sequencer_public_api}", f"{local_sequencer_admin_api}:{pod_sequencer_admin_api}", "-n", node_pods.sequencer.metadata.namespace],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            preexec_fn=os.setsid
        )
        processes.append(sequencer_process)
        logging.info(f"Port forwarding set up for sequencer pod '{node_pods.sequencer.metadata.name}' on ports {local_sequencer_public_api} (public API) and {local_sequencer_admin_api} (admin API)")

        participant_process = subprocess.Popen(
            ["kubectl", "port-forward", f"pod/{node_pods.participant.metadata.name}", f"{local_participant_admin_api}:{pod_participant_admin_api}", f"{local_participant_ledger_api}:{pod_participant_ledger_api}", "-n", node_pods.participant.metadata.namespace],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            preexec_fn=os.setsid
        )
        processes.append(participant_process)
        logging.info(f"Port forwarding set up for participant pod '{node_pods.participant.metadata.name}' on ports {local_participant_admin_api} (admin API) and {local_participant_ledger_api} (ledger API)")

    return processes


def require_env(key: str) -> str:
    value = os.getenv(key)
    if not value:
        raise RuntimeError(f"Environment variable {key} is undefined")
    return value

def read_admin_api_secret(namespace: str) -> dict[str, str]:
    secret = client.CoreV1Api().read_namespaced_secret("splice-app-dsync-participant-admin-api-auth", namespace)
    return {k: base64.b64decode(v).decode() for k, v in secret.data.items()}

def get_participant_admin_api_tokens(pods: list[NodePods]) -> dict[str, str]:
    """
    Returns, for each participant, the env var (PARTICIPANT<i>_ADMIN_API_AUTH_TOKEN, referenced from local-dsync.conf)
    holding a token for its admin API, fetched from Auth0 with the credentials installed by Pulumi in the node's namespace.
    """
    tokens: dict[str, str] = {}
    for idx, node_pods in enumerate(pods):
        pod = node_pods.participant
        creds = read_admin_api_secret(pod.metadata.namespace)
        if "token" in creds:  # fixed tokens
            tokens[f"PARTICIPANT{idx+1}_ADMIN_API_AUTH_TOKEN"] = creds["token"]
            continue
        token_url = creds["url"].replace("/.well-known/openid-configuration", "/oauth/token")
        response = requests.post(
            token_url,
            json={
                "client_id": creds["client-id"],
                "client_secret": creds["client-secret"],
                "audience": creds["audience"],
                "grant_type": "client_credentials",
            },
            timeout=30,
        )
        response.raise_for_status()
        tokens[f"PARTICIPANT{idx+1}_ADMIN_API_AUTH_TOKEN"] = response.json()["access_token"]
        logging.info(f"Got admin API token for participant pod '{pod.metadata.name}' (client ID '{creds['client-id']}')")
    return tokens

def start_canton(console_only: bool = False, extra_env: dict[str, str] | None = None) -> subprocess.CompletedProcess[bytes]:
    config_file = os.path.join(os.path.dirname(__file__), "local-dsync.conf")
    bootstrap_file = os.path.join(os.path.dirname(__file__), "bootstrap-dsync.sc")
    return subprocess.run(
        ["canton"] + (["run"] if not console_only else []) + ["--no-tty", "-v", "-c", config_file] + ([] if console_only else [bootstrap_file]),
        stdout=sys.stdout,
        stderr=sys.stderr,
        check=False,
        env={**os.environ, **(extra_env or {})},
    )

def main(args: argparse.Namespace) -> int:
    config.load_kube_config()
    api_instance = client.CoreV1Api()

    all_namespaces = api_instance.list_namespace()
    node_namespaces = [ns.metadata.name for ns in all_namespaces.items if ns.metadata.name.startswith(f"{args.dsync_name}-")]
    logging.info(f"Found namespaces for dsync '{args.dsync_name}': {node_namespaces}")
    if len(node_namespaces) != 4:
        raise RuntimeError(f"Expected exactly 4 namespaces for dsync '{args.dsync_name}', but found {len(node_namespaces)}: {node_namespaces}")

    pods = [wait_and_get_node_pods(node_namespace, args.migration_id) for node_namespace in node_namespaces]
    admin_api_tokens = get_participant_admin_api_tokens(pods)
    processes = setup_port_forwarding(pods)

    logging.info("Port forwarding is set up. Starting Canton script.")
    try:
        result = start_canton(
            console_only=args.console_only,
            extra_env={**admin_api_tokens, "DSYNC_SERIAL": str(args.migration_id)},
        )
        logging.info("Canton bootstrap exited with code %s.", result.returncode)
        return result.returncode
    finally:
        for process in processes:
            try:
                os.killpg(os.getpgid(process.pid), signal.SIGTERM)
            except ProcessLookupError:
                pass

if __name__ == "__main__":
  logging.basicConfig(level=logging.INFO)
  args = parse_args()
  sys.exit(main(args))
