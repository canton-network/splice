#!/usr/bin/env bash

# Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
# SPDX-License-Identifier: Apache-2.0

if [ -z "${CI}" ]; then
    # we rely on dependabot for npm vulnerabilities so disable the audit check here for faster installs.
    npm install --no-update-notifier --no-audit
else
  # TODO(DACH-NY/cn-test-failures#10496): workaround, npm ci sometimes stalls without any output; the cause is unknown
  npm_ci_args=(--no-audit)
  installed=false
  for attempt in {1..5}; do
    timeout --kill-after=30s 5m npm ci "${npm_ci_args[@]}" && installed=true && break
    echo "npm ci attempt ${attempt} of 5 failed with exit code $? (124 or 137: no result within 5m)"
    npm_ci_args=(--no-audit --loglevel http)
    sleep 15
  done
  if [ "${installed}" != true ]; then
    echo "npm ci did not succeed in 5 attempts"
    exit 1
  fi
fi

if [ -f generated-packages.json ]; then
  node "$(dirname "${BASH_SOURCE[0]}")/../apps/scripts/link-generated-packages.mjs"
fi
