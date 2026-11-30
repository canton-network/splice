#!/usr/bin/env bash

# Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
# SPDX-License-Identifier: Apache-2.0

# Usage: gen-daml-docs.sh [--update-frozen] <frozen package dir>...
#
# Generates the Daml API docs into docs/src/app_dev/api. The frozen packages are the released API packages
# that use a prebuilt dar instead of compiling their sources; their docs are checked in in their `docs`
# subdirectory and copied. With `--update-frozen`, regenerates these checked-in docs instead.
#
# Run it via sbt, which passes the frozen packages: `sbt damlDocsGenerate` or `sbt damlFrozenDocsUpdate`.

set -eou pipefail

DOCS_DIR="$SPLICE_ROOT/docs"

UPDATE_FROZEN=false
if [[ "${1:-}" == "--update-frozen" ]]; then
    UPDATE_FROZEN=true
    shift
fi
if [[ $# -eq 0 ]]; then
    echo "Usage: $0 [--update-frozen] <frozen package dir>..." >&2
    exit 1
fi
FROZEN_DAML_PROJECTS=("$@")

# gen_project_docs <project dir> <output dir>
gen_project_docs () (
    local project_name
    project_name="$(basename "$1")"
    echo "(docs) generating $project_name"
    cd "$1"
    local -a DAML_FILES
    readarray -t DAML_FILES < <(find daml -name '*.daml')
    dpm docs --index-template "$DOCS_DIR/api-templates/$project_name-index-template.rst" "${DAML_FILES[@]}" --exclude-modules '**.Scripts.**' -f rst -o "$2"
    # Workaround for https://github.com/digital-asset/daml/pull/20889/files so we get toctrees again
    # shellcheck disable=SC2016
    find "$2" -name '*.rst' -exec sed -i.bak -e 's/^\* :doc:`\(.*\)`$/   \1/g' {} +
    find "$2" -name '*.rst.bak' -delete
)

if [[ "$UPDATE_FROZEN" == true ]]; then
    tmp_dir="$(mktemp -d)"
    trap 'rm -rf "$tmp_dir"' EXIT
    for project_dir in "${FROZEN_DAML_PROJECTS[@]}"
    do
        # The prebuilt dar is used instead of compiling the sources, but `dpm docs` needs the package database
        # that `dpm build` sets up. Build to a temporary dar, so that the prebuilt dar in `.daml/dist` stays as is.
        (cd "$project_dir" && dpm build -o "$tmp_dir/$(basename "$project_dir").dar" > /dev/null)
        rm -rf "$project_dir/docs"
        gen_project_docs "$project_dir" "$project_dir/docs"
    done
    exit 0
fi

DAML_PROJECT_FILES="\
  $(find "$SPLICE_ROOT/daml" "$SPLICE_ROOT/token-standard" "$SPLICE_ROOT/token-standard/examples" -maxdepth 2 \
    \( -name target -o -name .daml -o -name src \) -prune -o -name daml.yaml \
    -not \( -ipath '*-test*' -not -ipath '*splice-token-standard-v1-test*' -not -ipath '*test-trading-app*' \)  \
    -not -ipath '*splitwell*' \
    -not -ipath '*app-manager*' \
    -not -ipath '*dummy-holding*' \
    -not -ipath '*daml-ide-mono*' \
    -print)"
DAML_PROJECT_FILES=$(printf "%s\n" "$DAML_PROJECT_FILES" | grep -vf <(printf "%s\n" "${FROZEN_DAML_PROJECTS[@]}" | xargs -n1 basename))

for project_file in $DAML_PROJECT_FILES
do
    project_dir="$(dirname "$project_file")"
    gen_project_docs "$project_dir" "$DOCS_DIR/src/app_dev/api/$(basename "$project_dir")"
done

for project_dir in "${FROZEN_DAML_PROJECTS[@]}"
do
  project_name="$(basename "$project_dir")"
  echo "(docs) copying $project_name"
  mkdir -p "$DOCS_DIR/src/app_dev/api/$project_name"
  cp "$project_dir"/docs/* "$DOCS_DIR/src/app_dev/api/$project_name/"
done
