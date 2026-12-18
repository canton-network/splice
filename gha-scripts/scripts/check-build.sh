#!/usr/bin/env bash

# Copyright © Splice contributors

set -e
cd gha-scripts
npm ci
npm run build

if ! git diff --quiet || [ -n "$(git ls-files --others --exclude-standard)" ]; then
  echo "Build produced changes:"
  git status --short
  exit 1
fi
