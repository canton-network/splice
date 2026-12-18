# Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
# SPDX-License-Identifier: Apache-2.0

import pathlib
import tempfile
from typing import override
import unittest

import issue_slice

INDEX_HEADER = "ref\tdate\trun\tbranch\tjob\tcanton\tsummary\tdup_of\tcategory\tstatus\tfile"


def write(root: pathlib.Path, relative: str, text: str) -> None:
    path = root / relative
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")


class IssueSliceTest(unittest.TestCase):
    @override
    def setUp(self) -> None:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.dataset = pathlib.Path(tmp.name)
        write(self.dataset, "evidence/INDEX.tsv", "\n".join([
            INDEX_HEADER,
            "10100\t2026-12-01\t1\tmain\tjob\t3.8\tbob runs out of traffic\t\ttest\topen\tevidence/10100-bob-traffic.md",
            "10101\t2026-12-02\t2\tmain\tjob\t3.8\tsame as 10100\t10100 (A)\ttest\tclosed\tevidence/10101-dup-10100.md",
            "20200\t2026-12-03\t3\tmain\tjob\t3.8\tunrelated\t\ttest\topen\tevidence/20200-other.md",
        ]) + "\n")
        write(self.dataset, "evidence/10100-bob-traffic.md", "# 10100\n")
        write(self.dataset, "evidence/10101-dup-10100.md", "# 10101, duplicate of 10100\n")
        write(self.dataset, "evidence/20200-other.md", "# 20200\n")
        write(self.dataset, "evidence/2026-10-29-singles.md", "10100 was looked at here\n")
        write(self.dataset, "fixes/10100.md", "## 2026-12-18 burst raise: failed\n")
        write(self.dataset, "rounds/r1/comments/10100.md", "comment\n")
        write(self.dataset, "rounds/r1/README.md", "| 10100 | verdict |\n| 20200 | other |\n")
        write(self.dataset, "known-families.md", "\n".join([
            "# Families", "", "## Index", "| A | traffic | 10100 |", "",
            "## A. Traffic drained", "- Refs: 10100, 10101, run 5004351", "",
            "## B. Something else", "- Refs: 20200",
        ]) + "\n")

    def report(self, ref: int) -> str:
        return "\n".join(issue_slice.report(self.dataset, ref))

    def test_own_slice(self) -> None:
        out = self.report(10100)
        self.assertIn("2026-12-01  status open  duplicate of -  bob runs out of traffic", out)
        self.assertIn("duplicates of 10100 in the index: 10101", out)
        self.assertIn("packets:\n  evidence/10100-bob-traffic.md\n", out)
        self.assertIn("fix attempts:\n  fixes/10100.md\n", out)
        self.assertIn("comment bodies written for the issue:\n  rounds/r1/comments/10100.md\n", out)
        self.assertIn("  A  lines 6-8  Traffic drained", out)
        self.assertIn("related refs in these families (read on request):\n  10101  evidence/10101-dup-10100.md", out)
        self.assertIn("rounds/r1/README.md:1", out)
        self.assertIn("evidence/2026-10-29-singles.md:1", out)

    def test_other_refs_and_families_stay_out(self) -> None:
        out = self.report(10100)
        self.assertNotIn("20200", out)
        self.assertNotIn("Something else", out)
        self.assertNotIn("5004351", out)

    def test_duplicate_packet_is_listed_apart(self) -> None:
        out = self.report(10100)
        self.assertIn("other packets that name the ref (duplicates, follow-ups): 1, newest first\n"
                      "  evidence/10101-dup-10100.md", out)

    def test_unknown_ref(self) -> None:
        out = self.report(4242)
        for line in ("index row: none", "packets: none", "fix attempts: none",
                     "families (known-families.md): none", "also mentioned in: nothing else"):
            self.assertIn(line, out)

    def test_dated_file_names_are_not_refs(self) -> None:
        self.assertEqual(issue_slice.leading_refs("2026-10-29-singles.md"), set())
        self.assertEqual(issue_slice.leading_refs("12410-12412-bob.md"), {12410, 12412})
        self.assertEqual(issue_slice.leading_refs("12410.md"), {12410})


if __name__ == "__main__":
    unittest.main()
