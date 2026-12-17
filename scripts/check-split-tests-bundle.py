#!/usr/bin/env python

# Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
# SPDX-License-Identifier: Apache-2.0

# The split_tests action runs its committed bundle, dist/index.js, which nobody can review by
# reading it. This check rebuilds the bundle from src/ and package-lock.json and fails if the
# result differs from what is committed.

import subprocess
import sys
from collections.abc import Callable, Sequence
from pathlib import Path

ACTION_DIR = Path(".github/actions/tests/split_tests")
BUNDLE = "dist/index.js"
BUILD_COMMANDS: tuple[tuple[str, ...], ...] = (("npm", "ci"), ("npm", "run", "build"))
DIFF_COMMAND = ("git", "diff", "--exit-code", "--", BUNDLE)

# Runs a command in a directory and returns its exit code.
Runner = Callable[[Sequence[str], Path], int]


def run_command(cmd: Sequence[str], cwd: Path) -> int:
    return subprocess.run(cmd, cwd=cwd).returncode


def check(action_dir: Path, run: Runner = run_command) -> str | None:
    """Rebuilds the bundle in `action_dir`. Returns an error message, or None if the rebuilt
    bundle matches the committed one."""
    for cmd in BUILD_COMMANDS:
        if run(cmd, action_dir) != 0:
            return f"'{' '.join(cmd)}' failed in {action_dir}"
    if run(DIFF_COMMAND, action_dir) != 0:
        return (
            f"{action_dir / BUNDLE} does not match its sources. "
            f"Run 'npm ci && npm run build' in {action_dir} and commit the result."
        )
    return None


def main() -> None:
    repo_root = Path(__file__).resolve().parent.parent
    error = check(repo_root / ACTION_DIR)
    if error is not None:
        sys.exit(f"ERROR: {error}")
    print(f"{ACTION_DIR / BUNDLE} matches its sources.")


if __name__ == "__main__":
    main()
