// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

import { type JSX, useMemo, useState } from 'react';

import {
  AssignmentDraft,
  createDraft,
  Draft,
  draftSchema,
  draftStorageKey,
  formatBasisPoints,
  isParty,
  Owner,
  totalPercent,
} from './model';
import { PartyField } from './PartyField';

export function Editor({
  owner,
  assignmentId,
  preview,
}: {
  owner: Owner;
  assignmentId?: string;
  preview: (owner: Owner, draft: Draft) => void;
}): JSX.Element {
  const key = draftStorageKey(owner);
  const original = useMemo(() => createDraft(owner), [owner]);
  const [draft, setDraft] = useState(() => {
    const stored = localStorage.getItem(key);
    if (stored) {
      try {
        return draftSchema.parse(JSON.parse(stored));
      } catch {
        return original;
      }
    }
    return original;
  });
  const [rotate, setRotate] = useState(draft.rightsOwnerParty !== original.rightsOwnerParty);
  const stale = draft.contractId !== original.contractId;
  const dirty = JSON.stringify(draft) !== JSON.stringify(original);

  function save(next: Draft) {
    localStorage.setItem(key, JSON.stringify(next));
    setDraft(next);
  }

  function reset() {
    if (!window.confirm('Discard all unsaved changes for this rights owner?')) return;
    localStorage.removeItem(key);
    setDraft(original);
    setRotate(false);
  }

  const metadata =
    assignmentId === undefined
      ? undefined
      : owner.contract.payload.info.svNodeAssignments[assignmentId];
  const assignment = assignmentId === undefined ? undefined : draft.assignments[assignmentId];
  return (
    <section className="panel editor">
      <h2>{metadata ? metadata.svNodeName : owner.contract.payload.name}</h2>
      {stale && (
        <p className="error">
          This contract changed on the ledger. Reset to edit the current version.
        </p>
      )}
      {metadata && assignmentId !== undefined ? (
        <>
          <p className="muted">{owner.contract.payload.name}</p>
          <dl className="metadata">
            <div>
              <dt>SV reward weight</dt>
              <dd>{formatBasisPoints(BigInt(metadata.rewardWeight))}</dd>
            </div>
            <div>
              <dt>Escrow beneficiaries</dt>
              <dd>
                {metadata.escrowBeneficiaries.length ? (
                  <ul>
                    {metadata.escrowBeneficiaries.map((row, i) => (
                      <li key={i}>
                        {row.beneficiary} · {formatBasisPoints(BigInt(row.rewardWeight))}
                      </li>
                    ))}
                  </ul>
                ) : (
                  'None'
                )}
              </dd>
            </div>
          </dl>
          {assignment && (
            <Beneficiaries
              value={assignment}
              update={next =>
                save({ ...draft, assignments: { ...draft.assignments, [assignmentId]: next } })
              }
            />
          )}
        </>
      ) : (
        <>
          <p className="muted party-id">{owner.contract.payload.info.rightsOwnerParty}</p>
          {rotate ? (
            <PartyField
              label="Replacement rights owner party"
              value={draft.rightsOwnerParty}
              onChange={rightsOwnerParty => save({ ...draft, rightsOwnerParty })}
            />
          ) : (
            <button type="button" className="secondary" onClick={() => setRotate(true)}>
              Change party
            </button>
          )}
        </>
      )}
      {(metadata || rotate || dirty) && (
        <div className="actions">
          <button type="button" className="secondary" onClick={reset} disabled={!dirty}>
            Reset
          </button>
          <button
            type="button"
            className="primary"
            onClick={() => preview(owner, draft)}
            disabled={!dirty || stale}
          >
            Submit for review
          </button>
        </div>
      )}
    </section>
  );
}

function Beneficiaries({
  value,
  update,
}: {
  value: AssignmentDraft;
  update: (value: AssignmentDraft) => void;
}) {
  const pending = value.pendingBeneficiary;
  return (
    <div className="stack">
      <PartyField
        label="Default beneficiary"
        value={value.defaultBeneficiary}
        onChange={defaultBeneficiary => update({ ...value, defaultBeneficiary })}
      />
      <div className="title">
        <h3>Beneficiaries</h3>
        <span>
          Total weight <strong>{totalPercent(value.beneficiaries)}%</strong>
        </span>
      </div>
      <p className="muted">
        Weights are percentages of non-escrowed rewards. The default beneficiary receives the
        remainder.
      </p>
      {value.beneficiaries.map((row, index) => (
        <div className="beneficiary" key={row.beneficiary}>
          <div className="party-id">{row.beneficiary}</div>
          <label>
            Weight (%)
            <input
              type="text"
              inputMode="decimal"
              value={row.percent}
              onChange={event =>
                update({
                  ...value,
                  beneficiaries: value.beneficiaries.map((entry, i) =>
                    i === index ? { ...entry, percent: event.target.value } : entry
                  ),
                })
              }
            />
          </label>
          <button
            type="button"
            className="remove"
            aria-label={`Remove beneficiary ${row.beneficiary}`}
            onClick={() =>
              update({
                ...value,
                beneficiaries: value.beneficiaries.filter((_, i) => i !== index),
              })
            }
          >
            ×
          </button>
        </div>
      ))}
      <div className="beneficiary add">
        <PartyField
          label="Add a beneficiary"
          value={pending}
          onChange={pendingBeneficiary => update({ ...value, pendingBeneficiary })}
        />
        <button
          type="button"
          className="secondary"
          disabled={
            !isParty(pending.trim()) ||
            value.beneficiaries.length >= 20 ||
            value.beneficiaries.some(row => row.beneficiary === pending.trim())
          }
          onClick={() => {
            update({
              ...value,
              pendingBeneficiary: '',
              beneficiaries: [...value.beneficiaries, { beneficiary: pending.trim(), percent: '' }],
            });
          }}
        >
          Add
        </button>
      </div>
    </div>
  );
}
