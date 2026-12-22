#!/usr/bin/env bash
# Copyright (c) 2026 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
# SPDX-License-Identifier: Apache-2.0

set -eou pipefail

repo_dir=$(cd "$(dirname "$0")/.." && pwd)
cd "$repo_dir"

if [[ " ${*} " == *" -h "* ]]; then
  ./scripts/start-backends-for-local-frontend-testing.sh -h
  echo "Also starts a local Wallet Gateway. Set WALLET_REPO to the built wallet checkout."
  exit 0
fi

wallet_repo=${WALLET_REPO:-"$repo_dir/../wallet"}
gateway_entry="$wallet_repo/wallet-gateway/remote/dist/index.js"
if [[ ! -f "$gateway_entry" ]]; then
  echo "Wallet Gateway build not found at $gateway_entry. Build the wallet checkout or set WALLET_REPO." >&2
  exit 1
fi
audience=${OIDC_AUTHORITY_LEDGER_API_AUDIENCE:-${SPLICE_APP_VALIDATOR_LEDGER_API_AUTH_AUDIENCE:-}}
if [[ -z "$audience" ]]; then
  echo "Set OIDC_AUTHORITY_LEDGER_API_AUDIENCE (normally provided by the dev shell)." >&2
  exit 1
fi

gateway_dir=$(mktemp -d "${TMPDIR:-/tmp}/splice-local-wallet.XXXXXXXX")
gateway_pid=
cleanup() {
  if [[ -n "$gateway_pid" ]]; then
    kill "$gateway_pid" 2>/dev/null || true
    wait "$gateway_pid" 2>/dev/null || true
  fi
  rm -rf "$gateway_dir"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

export SPLICE_LOCAL_WALLET_DIR="$gateway_dir" SPLICE_LOCAL_WALLET_AUDIENCE="$audience"
python3 - <<'PY'
import json
import os

directory = os.environ["SPLICE_LOCAL_WALLET_DIR"]
auth = {"method": "self_signed", "issuer": "self-signed",
        "audience": os.environ["SPLICE_LOCAL_WALLET_AUDIENCE"],
        "scope": "daml_ledger_api", "clientId": "sv1_validator_wallet_user",
        "clientSecret": "test"}
config = {
    "kernel": {"id": "splice-local-frontend", "clientType": "remote", "publicUrl": "http://localhost:3030"},
    "server": {"port": 3030, "allowedOrigins": "*", "dappPath": "/api/v0/dapp", "userPath": "/api/v0/user"},
    "signingProviders": {"participant": {}},
    "store": {"connection": {"type": "sqlite", "database": os.path.join(directory, "store.sqlite")}},
    "signingStore": {"connection": {"type": "sqlite", "database": os.path.join(directory, "signing.sqlite")}},
    "bootstrap": {
        "idps": [{"id": "local-self-signed", "type": "self_signed", "issuer": "self-signed"}],
        "networks": [{"id": "canton:splice-local", "name": "Splice local SV1", "description": "Local SV1 participant",
                      "identityProviderId": "local-self-signed", "auth": auth,
                      "adminAuth": {**auth, "clientId": "participant_admin"},
                      "ledgerApi": {"baseUrl": "http://127.0.0.1:6101"}}],
    },
}
with open(os.path.join(directory, "config.json"), "w") as f:
    json.dump(config, f)
PY

echo "Starting Wallet Gateway at http://localhost:3030 (SV1 HTTP Ledger API: 6101)"
node "$gateway_entry" -c "$gateway_dir/config.json" &
gateway_pid=$!

# Wait for this process to listen before starting the long-running Splice command.
for attempt in {1..30}; do
  if ! kill -0 "$gateway_pid" 2>/dev/null; then
    echo "Wallet Gateway exited during startup." >&2
    wait "$gateway_pid" || true
    exit 1
  fi
  if curl -fs --max-time 1 -o /dev/null http://localhost:3030/readyz; then
    break
  fi
  if [[ "$attempt" == 30 ]]; then
    echo "Wallet Gateway did not become reachable on port 3030." >&2
    exit 1
  fi
  sleep 1
done

./scripts/start-backends-for-local-frontend-testing.sh "$@"
