#!/usr/bin/env bash

# Copyright © Splice contributors

set -euo pipefail

# standardizes the flags we use for zizmor

zizmor \
  --offline \
  --strict-collection \
  --show-audit-urls=always \
  .github/workflows/ \
  .github/actions/ \
  .github/dependabot.yml \
  gha-scripts/actions/
