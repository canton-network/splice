#!/usr/bin/env bash

# Copyright © Splice contributors

set -eou pipefail

cd "$SPLICE_ROOT"

# all directories below daml/ ending in '-upgrade' are projects to be diffed
find daml/ -type d -path 'daml/*-upgrade' | \
  sed 's/-upgrade$//; s/daml\///' | \
  sort
