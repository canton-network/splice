// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

import { type JSX, type ReactNode } from 'react';

import { Assignment, changes, Draft, Owner, ratioPercent } from './model';

function DiffValues({ before, after }: { before?: ReactNode; after?: ReactNode }) {
  return (
    <div className="diff-values">
      {before && (
        <div className="diff-value diff-before">
          <span className="diff-label">
            <span aria-hidden="true">− </span>
            {after ? 'Before' : 'Removed'}
          </span>
          {before}
        </div>
      )}
      {after && (
        <div className="diff-value diff-after">
          <span className="diff-label">
            <span aria-hidden="true">+ </span>
            {before ? 'After' : 'Added'}
          </span>
          {after}
        </div>
      )}
    </div>
  );
}

function beneficiaryTerms(assignment: Assignment) {
  return new Map(
    assignment.beneficiaries.map((row, index) => [
      row.beneficiary,
      { percent: ratioPercent(row.rewardRatio), position: index + 1 },
    ])
  );
}

function AssignmentDiff({ before, after }: { before: Assignment; after: Assignment }) {
  const previous = beneficiaryTerms(before);
  const proposed = beneficiaryTerms(after);
  const previousOrder = [...previous.keys()].filter(party => proposed.has(party));
  const proposedOrder = [...proposed.keys()].filter(party => previous.has(party));
  // Ignore index shifts caused solely by adding or removing another beneficiary.
  const reordered = new Set(
    previousOrder.filter(
      (party, index) =>
        party !== proposedOrder[index] &&
        previous.get(party)?.position !== proposed.get(party)?.position
    )
  );
  const beneficiaries = [...new Set([...previous.keys(), ...proposed.keys()])].filter(
    party => reordered.has(party) || previous.get(party)?.percent !== proposed.get(party)?.percent
  );

  return (
    <div className="review-section">
      <h2>{after.svNodeName}</h2>
      {before.defaultBeneficiary !== after.defaultBeneficiary && (
        <div className="diff-field">
          <h3>Default beneficiary</h3>
          <DiffValues before={before.defaultBeneficiary} after={after.defaultBeneficiary} />
        </div>
      )}
      {beneficiaries.length > 0 && (
        <div className="diff-field">
          <h3>Beneficiaries</h3>
          <ul className="diff-beneficiaries" role="list">
            {beneficiaries.map(party => {
              const oldTerms = previous.get(party);
              const newTerms = proposed.get(party);
              const showPosition = reordered.has(party);
              return (
                <li key={party}>
                  <DiffValues
                    before={
                      oldTerms && (
                        <>
                          <strong>{oldTerms.percent}%</strong>
                          {showPosition && <span>Position {oldTerms.position}</span>}
                        </>
                      )
                    }
                    after={
                      newTerms && (
                        <>
                          <strong>{newTerms.percent}%</strong>
                          {showPosition && <span>Position {newTerms.position}</span>}
                        </>
                      )
                    }
                  />
                  <span className="party-id">{party}</span>
                </li>
              );
            })}
          </ul>
        </div>
      )}
    </div>
  );
}

export function Review({
  owner,
  draft,
  submitting,
  back,
  confirm,
}: {
  owner: Owner;
  draft: Draft;
  submitting: boolean;
  back: () => void;
  confirm: () => void;
}): JSX.Element {
  const update = changes(owner, draft);
  return (
    <section className="panel review">
      <h1>Review changes</h1>
      <p className="muted">{owner.contract.payload.name}</p>
      {update.rotating && (
        <div className="review-section">
          <h2>Rights owner party</h2>
          <DiffValues before={update.base.rightsOwnerParty} after={update.nextParty} />
          <p>The new party will control this rights owner contract after confirmation.</p>
        </div>
      )}
      {update.updatedAssignments.map(id => (
        <AssignmentDiff
          key={id}
          before={update.base.svNodeAssignments[id]}
          after={update.newInfo.svNodeAssignments[id]}
        />
      ))}
      {update.warnings.length > 0 && (
        <p className="notice" role="alert">
          The rights owner party and default beneficiary match before or after this change for{' '}
          {update.warnings.join(', ')}. Verify whether the other field needs to change as well.
        </p>
      )}
      <div className="actions">
        <button type="button" className="secondary" disabled={submitting} onClick={back}>
          Back to editing
        </button>
        <button type="button" className="primary" disabled={submitting} onClick={confirm}>
          {submitting ? 'Waiting for wallet approval…' : 'Confirm in wallet'}
        </button>
      </div>
    </section>
  );
}
