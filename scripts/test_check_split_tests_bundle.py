# Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
# SPDX-License-Identifier: Apache-2.0

import unittest
from collections.abc import Sequence
from pathlib import Path

from test_scripts import load_script

ACTION_DIR = Path("action")


class CheckSplitTestsBundleTest(unittest.TestCase):
    def check(self, failing: str | None) -> tuple[str | None, list[str]]:
        """Runs the check with a fake runner that fails the command starting with `failing`."""
        ran: list[str] = []

        def run(cmd: Sequence[str], cwd: Path) -> int:
            self.assertEqual(cwd, ACTION_DIR)
            ran.append(" ".join(cmd))
            return 1 if failing is not None and ran[-1].startswith(failing) else 0

        error: str | None = load_script("check-split-tests-bundle.py").check(ACTION_DIR, run)
        return error, ran

    def test_matching_bundle(self) -> None:
        error, ran = self.check(None)
        self.assertIsNone(error)
        self.assertEqual(ran, ["npm ci", "npm run build", "git diff --exit-code -- dist/index.js"])

    def test_differing_bundle(self) -> None:
        error, _ = self.check("git diff")
        assert error is not None
        self.assertIn("does not match its sources", error)

    def test_failed_build_is_not_compared(self) -> None:
        error, ran = self.check("npm run build")
        assert error is not None
        self.assertIn("'npm run build' failed", error)
        self.assertEqual(ran, ["npm ci", "npm run build"])
