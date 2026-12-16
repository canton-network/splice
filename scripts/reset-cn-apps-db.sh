#!/usr/bin/env bash
# Copyright © Splice contributors

set -eou pipefail

POSTGRES_MODE=docker # drop & create are the same for all modes

echo "Dropping DB for CN apps"
"${SPLICE_ROOT}"/scripts/postgres.sh "$POSTGRES_MODE" dropdb splice_apps

echo "Recreating DB for CN apps"
"${SPLICE_ROOT}"/scripts/postgres.sh "$POSTGRES_MODE" createdb splice_apps
