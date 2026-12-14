# Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
# SPDX-License-Identifier: Apache-2.0

import unittest

from test_scripts import load_script


class CheckGitFetchDepthTest(unittest.TestCase):
    def findings(self, path: str, *lines: str) -> list[str]:
        result: list[str] = load_script("check-git-fetch-depth.py").check_lines(path, lines)
        return result

    def test_unbounded_fetch_and_clone(self) -> None:
        self.assertEqual(len(self.findings("a.sh", "git fetch origin main", "git clone url")), 2)

    def test_bounded_fetches(self) -> None:
        self.assertEqual(
            self.findings(
                "a.sh",
                "git fetch --depth=1 origin main",
                "git fetch --filter=blob:none origin",
                "git fetch --deepen=5",
                "git clone --shallow-since=2026-01-01 url",
            ),
            [],
        )

    def test_fetch_depth_0_only_in_github(self) -> None:
        self.assertEqual(len(self.findings(".github/workflows/a.yml", "  fetch-depth: 0")), 1)
        self.assertEqual(self.findings("a.yml", "  fetch-depth: 0"), [])
        self.assertEqual(self.findings(".github/workflows/a.yml", "  fetch-depth: 1"), [])

    def test_comments_are_ignored(self) -> None:
        self.assertEqual(
            self.findings(
                ".github/workflows/a.yml",
                "# git fetch origin",
                "  persist-credentials: true # needed for later git operations (git fetch)",
                "  fetch-depth: 1 # not fetch-depth: 0",
            ),
            [],
        )

    def test_bound_in_comment_does_not_count(self) -> None:
        self.assertEqual(len(self.findings("a.sh", "git fetch origin # --depth=1 would be better")), 1)

    def test_allow_marker_on_line_or_line_above(self) -> None:
        self.assertEqual(
            self.findings(
                ".github/workflows/a.yml",
                "  fetch-depth: 0 # full-history-ok: needs tags",
                "# full-history-ok: needs history",
                "git fetch origin",
            ),
            [],
        )
        self.assertEqual(len(self.findings("a.sh", "# full-history-ok: x", "", "git fetch origin")), 1)

    def test_quoted_fetch_depth_0(self) -> None:
        self.assertEqual(len(self.findings(".github/workflows/a.yml", '  fetch-depth: "0"', "  fetch-depth: '0'")), 2)
        self.assertEqual(self.findings(".github/workflows/a.yml", '  fetch-depth: "10"'), [])

    def test_git_options_before_subcommand(self) -> None:
        self.assertEqual(
            len(self.findings("a.sh", "git -C dir fetch origin", "git -c k=v clone url", "git --git-dir=x fetch origin")),
            3,
        )
        self.assertEqual(self.findings("a.sh", 'git -C "$dir" fetch --depth=1 origin', "git log fetch"), [])
