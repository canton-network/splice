#! /usr/bin/env bash

# Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
# SPDX-License-Identifier: Apache-2.0

set -euo pipefail

# If we are on a release branch, or on a commit that is on a release branch (but not on main),
# prints the version number of the release. Otherwise, exits silently with 0.

# If we're on a release branch, just return the version number.
branch=$(git rev-parse --abbrev-ref HEAD)
if [[ $branch =~ ^release-line-[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    echo "${branch#release-line-}"
    exit 0
fi

# Check if we are on a commit that is on a release branch but not on the main branch.
# (when checking out Splice as a submodule, we might be losing the branch information).
sha=$(git rev-parse HEAD)
history_git=(git)
if [ "$(git rev-parse --is-shallow-repository)" = true ]; then
    # A separate repository, because fetching this history into the shallow clone makes git fetch trees one at a time
    history_dir="$(git rev-parse --path-format=absolute --git-common-dir)/release-line-history.git"
    [ -d "$history_dir" ] || git init --quiet --bare "$history_dir"
    history_git=(git --git-dir="$history_dir")
    # Not $sha itself: it may be a local commit, e.g. a backport cherry-pick, which origin refuses to send
    "${history_git[@]}" fetch --quiet --no-tags --filter=tree:0 "$(git remote get-url origin)" \
        '+refs/heads/main:refs/remotes/origin/main' '+refs/heads/release-line-*:refs/remotes/origin/release-line-*'
    if ! "${history_git[@]}" cat-file -e "$sha^{commit}" 2>/dev/null; then
        # No branch of origin contains $sha
        exit 0
    fi
fi
if ! ("${history_git[@]}" branch -r --contains "$sha" | grep -q "\borigin/main\b"); then
    if [[ $("${history_git[@]}" branch -r --contains "$sha") =~ origin/release-line-[0-9]+\.[0-9]+\.[0-9]+ ]]; then
        branch=$("${history_git[@]}" branch -r --contains "$sha" | grep -o 'origin/release-line-[0-9]\+\.[0-9]\+\.[0-9]\+' | head -n 1)
        echo "${branch#origin/release-line-}"
        exit 0
    fi
fi

exit 0
