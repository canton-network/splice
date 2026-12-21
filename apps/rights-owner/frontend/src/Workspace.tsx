// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

import { type JSX, useEffect, useState } from 'react';

import { Editor } from './Editor';
import {
  changes,
  Draft,
  draftStorageKey,
  errorMessage,
  formatBasisPoints,
  Owner,
  summarize,
} from './model';
import { Review } from './Review';
import { useScanProxy } from './ScanProxyContext';
import * as wallet from './walletGateway';

type Tab = { owner: string; assignment: string } | null;

export function Workspace({
  party,
  remoteWallet,
}: {
  party: string;
  remoteWallet: boolean;
}): JSX.Element {
  const proxy = useScanProxy();
  const [owners, setOwners] = useState<Owner[]>();
  const [tab, setTab] = useState<Tab>(null);
  const [review, setReview] = useState<{ owner: Owner; draft: Draft }>();
  const [previewError, setPreviewError] = useState('');
  const [loadError, setLoadError] = useState('');
  const [notice, setNotice] = useState('');
  const [submitting, setSubmitting] = useState(false);
  const [reload, setReload] = useState(0);
  const [submitted, setSubmitted] = useState<string[]>([]);

  useEffect(() => {
    const controller = new AbortController();
    let timer: ReturnType<typeof setTimeout>;
    let attempts = 0;
    async function loadOwners() {
      try {
        const result = await proxy.owners(party, controller.signal);
        if (controller.signal.aborted) return;
        setOwners(result);
        setLoadError('');
        if (result.some(item => submitted.includes(item.contract.contract_id)) && attempts < 10) {
          attempts += 1;
          timer = setTimeout(() => void loadOwners(), 1000);
        }
      } catch (error) {
        if (!controller.signal.aborted) setLoadError(errorMessage(error));
      }
    }
    void loadOwners();
    return () => {
      controller.abort();
      clearTimeout(timer);
    };
  }, [party, proxy, reload, submitted]);

  const confirmed = (owners ?? []).filter(
    item =>
      item.contract.payload.info.rightsOwnerParty === party &&
      !submitted.includes(item.contract.contract_id)
  );
  const syncing = owners?.some(item => submitted.includes(item.contract.contract_id));
  const summary = summarize(confirmed);
  const active = confirmed.find(
    item =>
      tab &&
      item.contract.payload.name === tab.owner &&
      Object.hasOwn(item.contract.payload.info.svNodeAssignments, tab.assignment)
  );

  function select(next: Tab) {
    setPreviewError('');
    setTab(next);
  }

  async function confirm() {
    if (!review || submitting) return;
    setSubmitting(true);
    setPreviewError('');
    let approvalWindow: Window | undefined;
    try {
      const update = changes(review.owner, review.draft);
      if (remoteWallet) approvalWindow = wallet.openApprovalWindow();
      const [current, rules] = await Promise.all([proxy.owners(party), proxy.rules()]);
      const fresh = current.find(
        item => item.contract.contract_id === review.owner.contract.contract_id
      );
      if (!fresh)
        throw new Error(
          'The rights owner contract changed. Return to editing and refresh the assignments.'
        );
      if (rules.dso_party_id !== fresh.contract.payload.dso)
        throw new Error('The DSO rules and rights owner belong to different DSOs.');
      const session = await wallet.session();
      if (!session?.accounts.some(account => account.partyId === party && !account.disabled)) {
        throw new Error('Reconnect the wallet account for this rights owner.');
      }
      await wallet.updateSvRightsOwner(fresh, rules.dso_rules, update);
      const key = draftStorageKey(fresh);
      if (localStorage.getItem(key) === JSON.stringify(review.draft)) localStorage.removeItem(key);
      setSubmitted(ids => [...ids, fresh.contract.contract_id]);
      setNotice('Changes confirmed on the ledger.');
      setReview(undefined);
      select(null);
    } catch (error) {
      setPreviewError(errorMessage(error));
    } finally {
      if (approvalWindow) wallet.closeUnusedApprovalWindow(approvalWindow);
      setSubmitting(false);
    }
  }

  function preview(owner: Owner, draft: Draft) {
    setPreviewError('');
    try {
      const update = changes(owner, draft);
      if (!update.rotating && !update.updatedAssignments.length)
        throw new Error('Make a change before submitting.');
      setReview({ owner, draft });
    } catch (error) {
      setPreviewError(errorMessage(error));
    }
  }

  return (
    <>
      {notice && (
        <p className="notice" role="status">
          {notice}
        </p>
      )}
      {loadError && (
        <p className="error" role="alert">
          {loadError}
        </p>
      )}
      {previewError && (
        <p className="error" role="alert">
          {previewError}
        </p>
      )}
      {review ? (
        <Review
          owner={review.owner}
          draft={review.draft}
          submitting={submitting}
          back={() => {
            setReview(undefined);
            setPreviewError('');
            setReload(value => value + 1);
          }}
          confirm={() => void confirm()}
        />
      ) : (
        <>
          <nav className="tabs" aria-label="Rights owner views">
            <button
              type="button"
              aria-current={!active ? 'page' : undefined}
              onClick={() => select(null)}
            >
              Summary
            </button>
            {confirmed.flatMap(item =>
              Object.entries(item.contract.payload.info.svNodeAssignments).map(
                ([id, assignment]) => (
                  <button
                    type="button"
                    key={JSON.stringify([item.contract.payload.name, id])}
                    aria-current={active === item && tab?.assignment === id ? 'page' : undefined}
                    onClick={() => select({ owner: item.contract.payload.name, assignment: id })}
                  >
                    {assignment.svNodeName}
                    <small>{item.contract.payload.name}</small>
                  </button>
                )
              )
            )}
          </nav>
          {active && tab ? (
            <Editor
              key={JSON.stringify([draftStorageKey(active), tab.assignment])}
              owner={active}
              assignmentId={tab.assignment}
              preview={preview}
            />
          ) : (
            <>
              <div className="title">
                <h1>Rights owner summary</h1>
                <button
                  type="button"
                  className="secondary"
                  onClick={() => setReload(value => value + 1)}
                >
                  Refresh
                </button>
              </div>
              {!owners && !loadError && <p role="status">Looking up rights owners…</p>}
              {syncing && <p role="status">Waiting for Scan to index the confirmed changes.</p>}
              {owners && !syncing && confirmed.length === 0 && (
                <p>No confirmed SV rights owner contracts found for this party.</p>
              )}
              {confirmed.length > 0 && (
                <>
                  <div className="metrics">
                    <section className="panel metric">
                      <span>Assigned nodes</span>
                      <strong>
                        {summary.nodes.toLocaleString()}{' '}
                        {summary.assignments > summary.nodes && (
                          <small>({summary.assignments.toLocaleString()} assignments)</small>
                        )}
                      </strong>
                      {summary.assignments > summary.nodes && (
                        <p>Multiple rights owners share one or more nodes.</p>
                      )}
                    </section>
                    <section className="panel metric">
                      <span>Total reward weight</span>
                      <strong>{formatBasisPoints(summary.weight)}</strong>
                    </section>
                    <section className="panel metric">
                      <span>Rewards allocated to beneficiaries</span>
                      <strong>
                        {summary.beneficiaryPercent === undefined
                          ? 'N/A'
                          : `${summary.beneficiaryPercent}%`}
                      </strong>
                      <p>Configured beneficiary shares weighted by assignment reward weight.</p>
                    </section>
                  </div>
                  <h2>Rights owner contracts</h2>
                  <div className="stack">
                    {confirmed.map(item => (
                      <Editor key={draftStorageKey(item)} owner={item} preview={preview} />
                    ))}
                  </div>
                </>
              )}
            </>
          )}
        </>
      )}
    </>
  );
}
