#!/usr/bin/env bash

# Copyright © Splice contributors

if [ -z "${CI}" ]; then
    # we rely on dependabot for npm vulnerabilities so disable the audit check here for faster installs.
    npm install --no-update-notifier --no-audit
else
  # shellcheck disable=SC2015
  for _ in {1..5}; do npm ci --no-audit && break || sleep 15; done
fi

if [ -f generated-packages.json ]; then
  node "$(dirname "${BASH_SOURCE[0]}")/../apps/scripts/link-generated-packages.mjs"
fi
