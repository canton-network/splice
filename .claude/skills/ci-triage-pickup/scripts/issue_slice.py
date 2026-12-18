#!/usr/bin/env python3

# Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
# SPDX-License-Identifier: Apache-2.0

"""List the part of the triage dataset that concerns one cn-test-failures issue.

Prints paths (relative to the dataset directory) and line ranges, not contents: the index row, the packets, the
family sections of known-families.md that name the ref, the fix attempts, the related refs of those families with
their packets, and the other files that mention the ref. Reads local files only. Usage, from the repo root:
  .claude/skills/ci-triage-pickup/scripts/issue_slice.py 12410 --dataset /path/to/cn-test-failures/ci-triage
"""
import argparse
import dataclasses
import pathlib
import re
import sys

MAX_RELATED = 30
MAX_MENTIONS = 20
INDEX_COLUMNS = 11
MAX_NAMED = 10
PACKETS = "packets"
ATTEMPTS = "fix attempts"
COMMENTS = "comment bodies written for the issue"
NAMED = "other packets that name the ref (duplicates, follow-ups)"


@dataclasses.dataclass(frozen=True)
class Family:
    family_id: str
    title: str
    first_line: int
    last_line: int
    refs: tuple[int, ...]


def token(ref: int) -> re.Pattern[str]:
    """The ref as a whole number, not as part of a run id, sha or timestamp."""
    return re.compile(rf"(?<![0-9A-Za-z]){ref}(?![0-9A-Za-z])")


def index_rows(dataset: pathlib.Path) -> list[list[str]]:
    index = dataset / "evidence" / "INDEX.tsv"
    if not index.is_file():
        return []
    rows = [line.split("\t") for line in index.read_text(encoding="utf-8").splitlines()[1:]]
    return [row for row in rows if len(row) >= INDEX_COLUMNS and row[0].isdigit()]


def families(dataset: pathlib.Path, ref: int) -> list[Family]:
    """The `## <id>. <title>` sections of known-families.md whose text names the ref."""
    catalogue = dataset / "known-families.md"
    if not catalogue.is_file():
        return []
    lines = catalogue.read_text(encoding="utf-8").splitlines()
    starts = [i for i, line in enumerate(lines) if line.startswith("## ")]
    found: list[Family] = []
    for start, end in zip(starts, [*starts[1:], len(lines)]):
        heading = re.match(r"## ([A-Z][A-Z0-9]*)\. (.*)", lines[start])
        body = "\n".join(lines[start:end])
        if heading is None or token(ref).search(body) is None:
            continue
        refs = sorted({int(n) for n in re.findall(r"(?<![0-9A-Za-z#/])(\d{4,5})(?![0-9A-Za-z])", body)})
        found.append(Family(heading.group(1), heading.group(2), start + 1, end, tuple(refs)))
    return found


def leading_refs(name: str) -> set[int]:
    """The refs a packet or comment file is about: `12410-12412-<slug>.md`, `12410.md`; not `2026-10-29-singles.md`."""
    if re.match(r"\d{4}-\d{2}-\d{2}", name) is not None:
        return set()
    prefix = re.match(r"(?:\d{4,5}[-.])+", name)
    return set() if prefix is None else {int(n) for n in re.findall(r"\d+", prefix.group(0))}


def files_about(dataset: pathlib.Path, ref: int) -> dict[str, list[pathlib.Path]]:
    """Dataset files by their relation to the ref, taken from the path only."""
    groups: dict[str, list[pathlib.Path]] = {key: [] for key in (PACKETS, ATTEMPTS, COMMENTS, NAMED)}
    for path in sorted(p for p in dataset.rglob("*") if p.is_file()):
        relative = path.relative_to(dataset)
        if relative.parts[0] == "fixes":
            if token(ref).search(str(relative)) is not None:
                groups[ATTEMPTS].append(path)
        elif ref in leading_refs(path.name):
            groups[COMMENTS if "comments" in relative.parts else PACKETS].append(path)
        elif token(ref).search(path.name) is not None:
            groups[NAMED].append(path)
    return groups


def mentions(dataset: pathlib.Path, ref: int, skip: set[pathlib.Path]) -> list[tuple[pathlib.Path, list[int]]]:
    found: list[tuple[pathlib.Path, list[int]]] = []
    for path in sorted(dataset.rglob("*.md"), reverse=True):
        if path in skip or path.name == "known-families.md":
            continue
        numbers = [i for i, line in enumerate(path.read_text(encoding="utf-8", errors="replace").splitlines(), 1)
                   if token(ref).search(line) is not None]
        if numbers:
            found.append((path, numbers))
    return found


def report(dataset: pathlib.Path, ref: int) -> list[str]:
    def rel(path: pathlib.Path) -> str:
        return str(path.relative_to(dataset))

    out = [f"ref {ref}, dataset {dataset}"]
    rows = index_rows(dataset)
    own = [row for row in rows if int(row[0]) == ref]
    out.append("")
    out.append("index row:" if own else "index row: none")
    for row in own:
        out.append(f"  {row[1]}  status {row[9] or '-'}  duplicate of {row[7] or '-'}  {row[6]}")
    children = [row[0] for row in rows if token(ref).search(row[7]) is not None and int(row[0]) != ref]
    if children:
        out.append(f"  duplicates of {ref} in the index: {' '.join(children)}")

    about = files_about(dataset, ref)
    for group in (PACKETS, ATTEMPTS, COMMENTS):
        out.append("")
        out.append(f"{group}:" if about[group] else f"{group}: none")
        out.extend(f"  {rel(p)}" for p in about[group])
    if about[NAMED]:
        out.append("")
        out.append(f"{NAMED}: {len(about[NAMED])}, newest first")
        out.extend(f"  {rel(p)}" for p in sorted(about[NAMED], reverse=True)[:MAX_NAMED])

    found = families(dataset, ref)
    out.append("")
    out.append("families (known-families.md):" if found else "families (known-families.md): none")
    related: set[int] = set()
    for family in found:
        out.append(f"  {family.family_id}  lines {family.first_line}-{family.last_line}  {family.title}")
        related.update(family.refs)
    related.discard(ref)
    packet_of = {int(row[0]): row[10] for row in rows}
    for path in sorted(p for p in dataset.rglob("*.md") if "evidence" in p.parts):
        for other in leading_refs(path.name):
            packet_of.setdefault(other, rel(path))
    known = sorted(r for r in related if r in packet_of)
    if known:
        out.append("")
        out.append("related refs in these families (read on request):")
        out.extend(f"  {other}  {packet_of[other]}" for other in known[-MAX_RELATED:])
        if len(known) > MAX_RELATED:
            out.append(f"  ... and {len(known) - MAX_RELATED} older ones")

    others = mentions(dataset, ref, {p for paths in about.values() for p in paths})
    out.append("")
    out.append("also mentioned in:" if others else "also mentioned in: nothing else")
    for path, numbers in others[:MAX_MENTIONS]:
        out.append(f"  {rel(path)}:{','.join(str(n) for n in numbers[:5])}")
    if len(others) > MAX_MENTIONS:
        out.append(f"  ... and {len(others) - MAX_MENTIONS} older files")
    return out


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("ref", type=int, help="cn-test-failures issue number")
    ap.add_argument("--dataset", type=pathlib.Path, required=True, help="the ci-triage directory of the dataset clone")
    args = ap.parse_args()
    dataset = args.dataset.resolve()
    if not (dataset / "known-families.md").is_file():
        sys.exit(f"{dataset} is not a triage dataset: no known-families.md")
    print("\n".join(report(dataset, args.ref)))


if __name__ == "__main__":
    main()
