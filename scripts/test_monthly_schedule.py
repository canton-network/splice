# Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
# SPDX-License-Identifier: Apache-2.0

import dataclasses
import datetime
import importlib.util
import json
import unittest
from pathlib import Path
from types import ModuleType
from typing import Any


def load_script() -> ModuleType:
    spec = importlib.util.spec_from_file_location(
        "monthly_schedule", Path(__file__).parent / "monthly-schedule.py"
    )
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


ms = load_script()

VERSION = "0.8"
MONTH = "2026-08"

BOARD: dict[str, Any] = {
    "columns": [
        {"id": "date", "title": ms.DATE_COLUMN_NAME, "type": "date"},
        {"id": "time", "title": ms.TIME_COLUMN_NAME, "type": "dropdown"},
        {"id": "network", "title": ms.NETWORK_COLUMN_NAME, "type": "status"},
        {"id": "activity", "title": ms.ACTIVITY_COLUMN_NAME, "type": "status"},
        {"id": "version", "title": ms.VERSION_COLUMN_NAME, "type": "dropdown"},
        {"id": "dep", "title": ms.DEPENDENCY_COLUMN_NAME, "type": "dependency"},
        {"id": "dev", "title": ms.DEV_COLUMN_NAME, "type": "checkbox"},
    ]
}


def events() -> list[Any]:
    result: list[Any] = ms.make_schedule(VERSION, "3.5", MONTH)
    return result


def final_items(schedule: list[Any]) -> list[Any]:
    """Final-board items exactly as the script would have created them."""
    items = [
        ms.FinalItem(
            item_id=str(100 + index),
            name=event.title,
            date=event.date,
            time=ms.EVENT_TIME_LABEL if event.timed else "",
            network=event.network,
            activity=event.activity,
            minor_versions=frozenset({event.minor_version}),
            dev=event.dev,
            depends_on=frozenset(),
        )
        for index, event in enumerate(schedule)
    ]
    ids = {item.name: item.item_id for item in items}
    return [
        dataclasses.replace(item, depends_on=frozenset({ids[event.depends_on]}))
        if event.depends_on
        else item
        for item, event in zip(items, schedule)
    ]


def by_name(items: list[Any], name: str) -> Any:
    return next(item for item in items if item.name == name)


class ReviewFinalBoardTest(unittest.TestCase):
    def test_matching_board_needs_no_changes(self) -> None:
        schedule = events()
        review = ms.review_final_board(VERSION, schedule, final_items(schedule))
        self.assertEqual(review.recreate, [])
        self.assertEqual(review.delete, [])
        self.assertEqual(len(review.keep), len(schedule))

    def test_deviating_and_missing_events_are_recreated(self) -> None:
        schedule = events()
        items = final_items(schedule)
        weekly = by_name(items, f"DevNet upgrades to Splice {VERSION}.1")
        config = by_name(items, f"TestNet Breaking Config Changes ({VERSION} Required)")
        items = [
            dataclasses.replace(weekly, date=weekly.date + datetime.timedelta(days=1))
            if item is weekly
            else item
            for item in items
            if item is not config
        ]
        review = ms.review_final_board(VERSION, schedule, items)
        self.assertEqual([event.title for event in review.recreate], [weekly.name, config.name])
        self.assertEqual(len(review.delete), 1)
        deleted, reasons = review.delete[0]
        self.assertEqual(deleted.item_id, weekly.item_id)
        self.assertEqual(reasons, ["Date is '2026-08-11', expected '2026-08-10'"])

    def test_duplicates_and_stale_items_are_deleted(self) -> None:
        schedule = events()
        items = final_items(schedule)
        weekly = by_name(items, f"MainNet upgrades to Splice {VERSION}.0")
        duplicate = dataclasses.replace(weekly, item_id="900")
        stale = dataclasses.replace(
            by_name(items, f"Cut Splice {VERSION}.0"),
            item_id="901",
            name=f"Cut Canton & WG releases for Splice {VERSION}.0",
        )
        other_version = dataclasses.replace(stale, item_id="902", minor_versions=frozenset({"0.9"}))
        review = ms.review_final_board(VERSION, schedule, items + [duplicate, stale, other_version])
        self.assertEqual(review.recreate, [])
        self.assertEqual([item.item_id for item, _ in review.delete], ["900", "901"])

    def test_dependency_pairs_are_recreated_together(self) -> None:
        schedule = events()
        items = final_items(schedule)
        freeze = by_name(items, "TestNet Topology Freeze (0.8 Required) (August 2026)")
        lsu = by_name(items, "TestNet LSU (0.8 Required) (August 2026)")

        moved_freeze = [
            dataclasses.replace(item, time="") if item is freeze else item for item in items
        ]
        review = ms.review_final_board(VERSION, schedule, moved_freeze)
        self.assertEqual([event.title for event in review.recreate], [freeze.name, lsu.name])
        self.assertEqual(
            [item.item_id for item, _ in review.delete], [freeze.item_id, lsu.item_id]
        )

        unlinked_lsu = [
            dataclasses.replace(item, depends_on=frozenset()) if item is lsu else item
            for item in items
        ]
        review = ms.review_final_board(VERSION, schedule, unlinked_lsu)
        self.assertEqual([event.title for event in review.recreate], [freeze.name, lsu.name])

    def test_dev_only_ignores_non_dev_items(self) -> None:
        schedule = [event for event in events() if event.dev]
        items = final_items(events())
        review = ms.review_final_board(VERSION, schedule, items)
        self.assertEqual(review.recreate, [])
        self.assertEqual(review.delete, [])


class ParseFinalItemTest(unittest.TestCase):
    def test_parses_column_values(self) -> None:
        item = ms.parse_final_item(
            BOARD,
            {
                "id": 7,
                "name": "TestNet LSU",
                "column_values": [
                    {"id": "date", "text": "2026-08-26", "value": json.dumps({"date": "2026-08-26"})},
                    {"id": "time", "text": "9:00 am", "value": None},
                    {"id": "network", "text": "TestNet", "value": None},
                    {"id": "activity", "text": ms.ACTIVITY_LSU, "value": None},
                    {"id": "version", "text": "0.7, 0.8", "value": None},
                    {"id": "dep", "text": "", "value": None, "linked_item_ids": ["5"]},
                    {"id": "dev", "text": "v", "value": json.dumps({"checked": "true"})},
                ],
            },
        )
        self.assertEqual(
            item,
            ms.FinalItem(
                item_id="7",
                name="TestNet LSU",
                date=datetime.date(2026, 8, 26),
                time="9:00 am",
                network="TestNet",
                activity=ms.ACTIVITY_LSU,
                minor_versions=frozenset({"0.7", "0.8"}),
                dev=True,
                depends_on=frozenset({"5"}),
            ),
        )

    def test_parses_empty_values_and_legacy_dependency(self) -> None:
        item = ms.parse_final_item(
            BOARD,
            {
                "id": "8",
                "name": "x",
                "column_values": [
                    {"id": "date", "text": "", "value": None},
                    {"id": "network", "text": None, "value": None},
                    {
                        "id": "dep",
                        "text": "",
                        "value": json.dumps({"linkedPulseIds": [{"linkedPulseId": 5}]}),
                    },
                ],
            },
        )
        self.assertIsNone(item.date)
        self.assertEqual(item.network, "")
        self.assertFalse(item.dev)
        self.assertEqual(item.depends_on, frozenset({"5"}))


if __name__ == "__main__":
    unittest.main()
