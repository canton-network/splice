#!/usr/bin/env python3
# Copyright (c) 2026 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
# SPDX-License-Identifier: Apache-2.0

"""Set up digital-asset-2 as an SV rights owner on a local dev network."""

from __future__ import annotations

import argparse
import base64
from datetime import datetime, timezone
import hmac
import json
import os
import sys
import time
from typing import Any
from urllib.error import HTTPError, URLError
from urllib.parse import quote
from urllib.request import ProxyHandler, Request, build_opener
from uuid import uuid4

Json = dict[str, Any]

PARTY_HINT = "digital-asset-2"
SECOND_PARTY_HINT = "digital-asset-eng-2"
WALLET_USER = "sv1_validator_wallet_user"
FIXTURE_NAMES = ("DA-2 Local Owner 1", "DA-2 Local Owner 2")
GOVERNANCE = "#splice-dso-governance:"
AMULET = "#splice-amulet:"
RULES = GOVERNANCE + "Splice.DsoRules:DsoRules"
VOTE = GOVERNANCE + "Splice.DsoRules:VoteRequest"
REWARD_STATE = GOVERNANCE + "Splice.DSO.SvState:SvRewardState"
OWNER = AMULET + "Splice.Amulet.SvRightsOwner:SvRightsOwner"
OPEN_ROUND = AMULET + "Splice.Round:OpenMiningRound"
MIGRATE = "MigrateToOnLedgerSvRightsOwners"
ADD = "AddSvRightsOwner"
INSTRUCTIONS = {
    action: GOVERNANCE + f"Splice.DSO.Instruction:{action}Instruction" for action in (MIGRATE, ADD)
}
TEMPLATES = (RULES, VOTE, REWARD_STATE, OWNER, OPEN_ROUND, *INSTRUCTIONS.values())


class SetupError(Exception):
    pass


def test_token(user: str = "sv1") -> str:
    def encode(data: bytes) -> bytes:
        return base64.urlsafe_b64encode(data).rstrip(b"=")

    audience = (
        os.environ.get("OIDC_AUTHORITY_LEDGER_API_AUDIENCE")
        or os.environ.get("SPLICE_APP_VALIDATOR_LEDGER_API_AUTH_AUDIENCE")
        or "https://canton.network.global"
    )
    header = encode(b'{"alg":"HS256","typ":"JWT"}')
    claims = encode(json.dumps({"sub": user, "aud": [audience]}).encode())
    message = header + b"." + claims
    return (message + b"." + encode(hmac.digest(b"test", message, "sha256"))).decode()


class LocalLedger:
    def __init__(self) -> None:
        self.http = build_opener(ProxyHandler({}))
        self.dso: str = self.request(5012, "/api/scan/v0/dso-party-id")["dso_party_id"]

    def request(
        self, port: int, path: str, payload: Json | None = None, *, user: str | None = None
    ) -> Any:
        if user is None:
            user = {6101: "sv1", 6201: "sv2"}.get(port)
        request = Request(
            f"http://127.0.0.1:{port}{path}",
            data=None if payload is None else json.dumps(payload).encode(),
            headers={"Authorization": f"Bearer {test_token(user)}"} if user is not None else {},
        )
        if payload is not None:
            request.add_header("Content-Type", "application/json")
        try:
            with self.http.open(request, timeout=30) as response:
                return json.load(response)
        except HTTPError as error:
            detail = error.read().decode(errors="replace")
            raise SetupError(f"{path} returned HTTP {error.code}: {detail}") from error
        except URLError as error:
            raise SetupError(f"Local service on port {port} is unavailable: {error.reason}") from error

    def snapshot(self) -> dict[str, list[Json]]:
        offset = self.request(6101, "/v2/state/ledger-end")["offset"]
        cumulative = [
            {"identifierFilter": {"TemplateFilter": {"value": {"templateId": template}}}}
            for template in TEMPLATES
        ]
        rows = self.request(
            6101,
            "/v2/state/active-contracts",
            {
                "activeAtOffset": offset,
                "eventFormat": {"verbose": True, "filtersByParty": {self.dso: {"cumulative": cumulative}}},
            },
        )
        contracts: dict[str, list[Json]] = {template: [] for template in TEMPLATES}
        for row in rows:
            active = row.get("contractEntry", {}).get("JsActiveContract")
            if active is not None:
                event = active["createdEvent"]
                module_and_entity = event["templateId"].split(":", 1)[1]
                contracts[f"#{event['packageName']}:{module_and_entity}"].append(event)
        return contracts

    def exercise(
        self, rules: Json, party: str, choice: str, argument: Json, *, port: int = 6101
    ) -> None:
        self.request(
            port,
            "/v2/commands/submit-and-wait",
            {
                "commandId": str(uuid4()),
                "actAs": [party],
                "readAs": [self.dso],
                "commands": [
                    {
                        "ExerciseCommand": {
                            "templateId": RULES,
                            "contractId": rules["contractId"],
                            "choice": f"DsoRules_{choice}",
                            "choiceArgument": argument,
                        },
                    },
                ],
            },
        )


def only(contracts: list[Json], description: str) -> Json:
    if len(contracts) != 1:
        raise SetupError(f"Expected one {description}, found {len(contracts)}.")
    return contracts[0]


def live(contract: Json, deadline: str) -> bool:
    expires_at = datetime.fromisoformat(contract["createArgument"][deadline].replace("Z", "+00:00"))
    return expires_at > datetime.now(timezone.utc)


def setup(ledger: LocalLedger, check: bool) -> None:
    for _ in range(8):
        active = ledger.snapshot()
        rules = only(active[RULES], "active DsoRules contract")
        payload = rules["createArgument"]
        members = payload["svs"]
        if len(members) != 1 or members[0][0].split("::")[0] != PARTY_HINT:
            raise SetupError(f"Expected the single-SV local setup with {PARTY_HINT} as its sole SV.")
        party, member = members[0]
        for owner in active[OWNER]:
            if owner["createArgument"]["info"]["rightsOwnerParty"] == party:
                print(f"{party} owns SV rights as {owner['createArgument']['name']}.")
                return

        name = member["name"]
        migrating = payload.get("svRightsOwners") is None
        if any(owner["createArgument"]["name"] == name for owner in active[OWNER]):
            raise SetupError(f"The SV rights owner name {name} is already in use by another party.")
        weight = str(member["svRewardWeight"]) if migrating else "0"
        info = {
            "rightsOwnerParty": party,
            "svNodeAssignments": {
                "assignment-1": {
                    "svNodeName": name,
                    "rewardWeight": weight,
                    "escrowBeneficiaries": [],
                    "beneficiaries": [],
                    "defaultBeneficiary": party,
                },
            },
        }
        if migrating:
            action_name = MIGRATE
            fields = {"svRightsOwners": {name: info}}
            reward_state = only(
                [c for c in active[REWARD_STATE] if c["createArgument"]["svName"] == name],
                f"active SvRewardState for {name}",
            )
            execution = {"svOperatorRewardStateCids": {name: reward_state["contractId"]}}
        else:
            action_name = ADD
            fields = {"name": name, "info": info}
            rounds = sorted(active[OPEN_ROUND], key=lambda c: int(c["createArgument"]["round"]["number"]))
            if len(rounds) != 3:
                raise SetupError(f"Expected three active open mining rounds, found {len(rounds)}.")
            execution = {
                "openMiningRoundTriple": {f"round{i}Cid": c["contractId"] for i, c in enumerate(rounds)},
            }

        action = {
            "tag": "ARC_DsoRules",
            "value": {"dsoAction": {"tag": f"SRARC_{action_name}", "value": fields}},
        }
        if check:
            print(f"Planned for {party}: {action_name} as {name} with reward weight {weight}.")
            return

        try:
            advance(ledger, rules, active, party, action_name, fields, action, execution)
        except SetupError as error:
            # The close-vote trigger or the reward collector can consume a contract read in this snapshot.
            if not any(code in str(error) for code in ("CONTRACT_NOT_FOUND", "INACTIVE_CONTRACTS")):
                raise
            time.sleep(0.5)
    raise SetupError("Could not verify an active SV rights owner after eight attempts. Rerun to resume.")


def advance(
    ledger: LocalLedger,
    rules: Json,
    active: dict[str, list[Json]],
    party: str,
    action_name: str,
    fields: Json,
    action: Json,
    execution: Json,
    second_voter: tuple[str, str] | None = None,
) -> None:
    instructions = [c for c in active[INSTRUCTIONS[action_name]] if live(c, "expiresAt")]
    for contract in instructions:
        payload = contract["createArgument"]
        if all(payload.get(key) == value for key, value in fields.items()):
            ledger.exercise(rules, party, f"Execute{action_name}Instruction", {
                "instructionCid": contract["contractId"], "svOperator": party, **execution,
            })
            return
        if action_name == MIGRATE or payload["name"] == fields["name"]:
            raise SetupError(f"A different {action_name} instruction is already active.")

    for vote in active[VOTE]:
        if vote["createArgument"]["action"] == action and live(vote, "voteBefore"):
            if second_voter is not None:
                voter, name = second_voter
                votes = dict(vote["createArgument"]["votes"])
                if not votes.get(name, {}).get("accept", False):
                    ledger.exercise(
                        rules,
                        voter,
                        "CastVote",
                        {
                            "requestCid": vote["contractId"],
                            "vote": {
                                "sv": voter,
                                "accept": True,
                                "reason": {"url": "", "body": "Approve the local DA-2 fixture"},
                                "optCastAt": None,
                            },
                        },
                        port=6201,
                    )
                    return
            ledger.exercise(rules, party, "CloseVoteRequest", {
                "requestCid": vote["contractId"], "amuletRulesCid": None, "sv": party,
            })
            return
    ledger.exercise(rules, party, "RequestVote", {
        "requester": party,
        "action": action,
        "reason": {"url": "", "body": "Set up digital-asset-2 for local SV rights owner testing"},
        "voteRequestTimeout": None,
        "targetEffectiveAt": None,
    })


def fixture_infos(party: str, dso: str, first: Json, second: Json) -> dict[str, Json]:
    def assignment(operator: Json, weight: int, beneficiary: str) -> Json:
        return {
            "svNodeName": operator["name"],
            "rewardWeight": str(weight),
            "escrowBeneficiaries": [],
            "beneficiaries": [],
            "defaultBeneficiary": beneficiary,
        }

    first_weight = int(first["svRewardWeight"])
    second_weight = int(second["svRewardWeight"])
    if first_weight % 2:
        raise SetupError("DA-2's SV weight must be even to split it into two identical assignments.")
    shared = assignment(first, first_weight // 2, party)
    return {
        FIXTURE_NAMES[0]: {
            "rightsOwnerParty": party,
            "svNodeAssignments": {
                "shared": shared,
                "sv2-owner-1": assignment(second, second_weight // 2, party),
            },
        },
        FIXTURE_NAMES[1]: {
            "rightsOwnerParty": party,
            "svNodeAssignments": {
                "shared": shared,
                "sv2-owner-2": assignment(second, second_weight - second_weight // 2, dso),
            },
        },
    }


def setup_two_owners(ledger: LocalLedger, check: bool) -> None:
    for _ in range(24):
        active = ledger.snapshot()
        rules = only(active[RULES], "active DsoRules contract")
        payload = rules["createArgument"]
        members = {party.split("::")[0]: (party, member) for party, member in payload["svs"]}
        if members.keys() != {PARTY_HINT, SECOND_PARTY_HINT}:
            raise SetupError("Use the local two-SV topology (-l) with DA-2 and DA Eng 2.")
        party, first = members[PARTY_HINT]
        voter, second = members[SECOND_PARTY_HINT]
        wallet_user = ledger.request(6101, f"/v2/users/{WALLET_USER}", user=WALLET_USER)["user"]
        if wallet_user.get("primaryParty") != party:
            raise SetupError(f"Expected {WALLET_USER} to have {party} as its primary party.")

        desired = fixture_infos(party, ledger.dso, first, second)
        existing = {}
        for contract in active[OWNER]:
            owner = contract["createArgument"]
            name, info = owner["name"], owner["info"]
            if name in desired:
                assignments = info["svNodeAssignments"]
                expected = desired[name]["svNodeAssignments"]
                if info["rightsOwnerParty"] != party or {
                    key: value["svNodeName"] for key, value in assignments.items()
                } != {key: value["svNodeName"] for key, value in expected.items()}:
                    raise SetupError(f"Existing contract {name} has a different owner or assignment layout.")
                existing[name] = contract
            elif info["rightsOwnerParty"] == party:
                raise SetupError(f"{party} already owns {name}. Use a fresh local ledger for this fixture.")

        if existing.keys() == desired.keys():
            shared = [c["createArgument"]["info"]["svNodeAssignments"]["shared"] for c in existing.values()]
            if shared[0] != shared[1]:
                raise SetupError("The existing DA-2 contracts have different shared assignments.")
            if not check:
                wait_for_scan(ledger, party, {contract["contractId"] for contract in existing.values()})
            print(f"{party} owns {', '.join(desired)} with two assignments each.", flush=True)
            return

        if payload.get("svRightsOwners") is None:
            action_name = MIGRATE
            fields: Json = {"svRightsOwners": desired}
            execution: Json = {
                "svOperatorRewardStateCids": {
                    name: only(
                        [c for c in active[REWARD_STATE] if c["createArgument"]["svName"] == name],
                        f"active SvRewardState for {name}",
                    )["contractId"]
                    for name in (first["name"], second["name"])
                },
            }
        else:
            action_name = ADD
            name = next(name for name in desired if name not in existing)
            fields = {"name": name, "info": desired[name]}
            rounds = sorted(active[OPEN_ROUND], key=lambda c: int(c["createArgument"]["round"]["number"]))
            if len(rounds) != 3:
                raise SetupError(f"Expected three active open mining rounds, found {len(rounds)}.")
            execution = {
                "openMiningRoundTriple": {f"round{i}Cid": c["contractId"] for i, c in enumerate(rounds)},
            }

        if check:
            missing = ", ".join(sorted(desired.keys() - existing.keys()))
            print(f"Planned for {party}: {action_name} for {missing}.")
            return

        action = {
            "tag": "ARC_DsoRules",
            "value": {"dsoAction": {"tag": f"SRARC_{action_name}", "value": fields}},
        }
        try:
            advance(ledger, rules, active, party, action_name, fields, action, execution, (voter, second["name"]))
        except SetupError as error:
            if not any(code in str(error) for code in ("CONTRACT_NOT_FOUND", "INACTIVE_CONTRACTS")):
                raise
            time.sleep(0.5)

    raise SetupError("Could not verify the two DA-2 contracts after 24 attempts. Rerun --two-owners to resume.")


def wait_for_scan(ledger: LocalLedger, party: str, contract_ids: set[str]) -> None:
    for _ in range(30):
        response = ledger.request(5012, f"/api/scan/v0/sv-rights-owners/by-party/{quote(party, safe='')}")
        if {row["contract"]["contract_id"] for row in response["sv_rights_owners"]} == contract_ids:
            break
        time.sleep(1)
    else:
        raise SetupError("Scan did not report both fixture contracts within 30 seconds.")


def main() -> int:
    parser = argparse.ArgumentParser(
        description=__doc__,
        epilog=(
            "Requires a running wall-clock local network. For --two-owners, start the backends "
            "with ./scripts/start-backends-for-local-frontend-testing-with-wallet.sh -l. "
            "On a legacy ledger, migration preserves the existing reward weight per SV node. "
            "On an already migrated ledger, new owners start with zero additional weight."
        ),
    )
    parser.add_argument("--check", action="store_true", help="inspect the running ledger without submitting commands")
    parser.add_argument("--two-owners", action="store_true", help="seed two DA-2 contracts on a running two-SV network")
    args = parser.parse_args()
    try:
        if args.two_owners:
            setup_two_owners(LocalLedger(), args.check)
        else:
            setup(LocalLedger(), args.check)
    except KeyboardInterrupt:
        return 130
    except (SetupError, TimeoutError) as error:
        print(f"SV rights owner setup failed: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
