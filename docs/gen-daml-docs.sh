#!/usr/bin/env bash

# Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
# SPDX-License-Identifier: Apache-2.0

# Usage:
#   gen-daml-docs.sh                  generate the Daml API docs into docs/src/app_dev/api
#   gen-daml-docs.sh --update-frozen  regenerate the checked-in docs of the frozen packages
#                                     (use `sbt damlFrozenDocsUpdate`, which builds their dependencies first)

set -eou pipefail

DOCS_DIR="$SPLICE_ROOT/docs"

# gen_project_docs <project dir relative to SPLICE_ROOT> <project name> <output dir>
gen_project_docs () (
    echo "(docs) generating $2"
    cd "$SPLICE_ROOT/$1"
    local -a DAML_FILES
    readarray -t DAML_FILES < <(find daml -name '*.daml')
    dpm docs --index-template "$DOCS_DIR/api-templates/$2-index-template.rst" "${DAML_FILES[@]}" --exclude-modules '**.Scripts.**' -f rst -o "$3"
    # Workaround for https://github.com/digital-asset/daml/pull/20889/files so we get toctrees again
    # shellcheck disable=SC2016
    find "$3" -name '*.rst' -exec sed -i.bak -e 's/^\* :doc:`\(.*\)`$/   \1/g' {} +
    find "$3" -name '*.rst.bak' -delete
)

# We explicitly exclude from the generated docs API packages that were released and must remain stable (thus are also not compiled any more)
# (their docs are checked in in a `docs` subfolder of the project, run `sbt damlFrozenDocsUpdate` to regenerate them)
NON_COMPILED_DAML_PROJECTS=(
    "$SPLICE_ROOT/daml/splice-api-featured-app-v1"
    "$SPLICE_ROOT/daml/splice-api-featured-app-v2"
    "$SPLICE_ROOT/daml/splice-api-reward-assignment-v1"
    "$SPLICE_ROOT/daml/splice-api-token-burn-mint-v1"
    "$SPLICE_ROOT/token-standard/splice-api-token-allocation-v1"
    "$SPLICE_ROOT/token-standard/splice-api-token-transfer-instruction-v1"
    "$SPLICE_ROOT/token-standard/splice-api-token-allocation-instruction-v1"
    "$SPLICE_ROOT/token-standard/splice-api-token-allocation-request-v1"
    "$SPLICE_ROOT/token-standard/splice-api-token-metadata-v1"
    "$SPLICE_ROOT/token-standard/splice-api-token-holding-v1"
    "$SPLICE_ROOT/token-standard/splice-api-token-holding-v2"
    "$SPLICE_ROOT/token-standard/splice-api-token-transfer-events-v2"
    "$SPLICE_ROOT/token-standard/splice-api-token-transfer-instruction-v2"
    "$SPLICE_ROOT/token-standard/splice-api-token-allocation-v2"
    "$SPLICE_ROOT/token-standard/splice-api-token-allocation-request-v2"
    "$SPLICE_ROOT/token-standard/splice-api-token-allocation-instruction-v2"
)

if [[ "${1:-}" == "--update-frozen" ]]; then
    RST_HEADER="..
   Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
..
   SPDX-License-Identifier: Apache-2.0
"
    tmp_dir="$(mktemp -d)"
    trap 'rm -rf "$tmp_dir"' EXIT
    for project_dir in "${NON_COMPILED_DAML_PROJECTS[@]}"
    do
        project_name="$(basename "$project_dir")"
        # The prebuilt dar is used instead of compiling the sources, but `dpm docs` needs the package database
        # that `dpm build` sets up. Build to a temporary dar, so that the prebuilt dar in `.daml/dist` stays as is.
        echo "(docs) setting up the package database of $project_name"
        (cd "$project_dir" && dpm build -o "$tmp_dir/$project_name.dar" > /dev/null)
        rm -rf "$project_dir/docs"
        gen_project_docs "${project_dir#"$SPLICE_ROOT"/}" "$project_name" "$project_dir/docs"
        # The index template has the license header, the generated module docs do not.
        for rst_file in "$project_dir"/docs/*.rst
        do
            if [[ "$(head -n 1 "$rst_file")" != ".." ]]; then
                { printf '%s\n' "$RST_HEADER"; cat "$rst_file"; } > "$tmp_dir/header.rst"
                mv "$tmp_dir/header.rst" "$rst_file"
            fi
        done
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
DAML_PROJECT_FILES=$(printf "%s\n" "$DAML_PROJECT_FILES" | grep -vf <(printf "%s\n" "${NON_COMPILED_DAML_PROJECTS[@]}" | xargs -n1 basename))

for project_file in $DAML_PROJECT_FILES
do
    project_dir="$(dirname "${project_file#"$SPLICE_ROOT"/}")"
    project_name="$(basename "$project_dir")"
    gen_project_docs "$project_dir" "$project_name" "$DOCS_DIR/src/app_dev/api/$project_name"
done

# For projects in NON_COMPILED_DAML_PROJECTS, we just copy the checked in docs
for project_dir in "${NON_COMPILED_DAML_PROJECTS[@]}"
do
  project_name="$(basename "$project_dir")"
  echo "(docs) copying $project_name"
  mkdir -p "$DOCS_DIR/src/app_dev/api/$project_name"
  cp "$project_dir"/docs/* "$DOCS_DIR/src/app_dev/api/$project_name/"
done
