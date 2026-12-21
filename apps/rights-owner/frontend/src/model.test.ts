// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { describe, expect, it, vi } from 'vitest';

import {
  changes,
  createDraft,
  Draft,
  formatBasisPoints,
  Owner,
  summarize,
  totalPercent,
} from './model';
import { Review } from './Review';
import { createScanProxy } from './scanProxy';
import {
  closeUnusedApprovalWindow,
  openApprovalWindow,
  restore,
  transaction,
} from './walletGateway';

vi.mock('@canton-network/dapp-sdk', () => ({
  DappSDK: class {
    async init() {}
    getConnectedProvider() {
      return null;
    }
  },
  RemoteAdapter: class {},
}));

it.each([
  [0n, '0_0000'],
  [3n, '0_0003'],
  [120000n, '12_0000'],
  [123456n, '12_3456'],
  [9007199254740993n, '900719925474_0993'],
])('formats reward weight %s with four digits after the underscore', (weight, expected) => {
  expect(formatBasisPoints(weight)).toBe(expected);
});

it('restores a fresh browser session without requesting status from an unconnected SDK', async () => {
  await expect(restore()).resolves.toBeNull();
});

describe('wallet approval window', () => {
  it('opens the window the SDK will reuse and closes it if preparation fails', () => {
    const popup = { focus: vi.fn(), close: vi.fn(), location: { href: 'about:blank' } };
    const open = vi.fn().mockReturnValue(popup);
    vi.stubGlobal('window', { open });
    try {
      const approvalWindow = openApprovalWindow();
      expect(open).toHaveBeenCalledWith('', 'wallet-popup', expect.any(String));
      expect(popup.focus).toHaveBeenCalledOnce();
      closeUnusedApprovalWindow(approvalWindow);
      expect(popup.close).toHaveBeenCalledOnce();
    } finally {
      vi.unstubAllGlobals();
    }
  });

  it('reports a blocked window before submitting and leaves the wallet approval page open', () => {
    const open = vi.fn().mockReturnValue(null);
    vi.stubGlobal('window', { open });
    try {
      expect(() => openApprovalWindow()).toThrow('Allow pop-ups for this site');

      const popup = {
        focus: vi.fn(),
        close: vi.fn(),
        get location() {
          throw new DOMException('Cross-origin window', 'SecurityError');
        },
      };
      open.mockReturnValue(popup);
      closeUnusedApprovalWindow(openApprovalWindow());
      expect(popup.close).not.toHaveBeenCalled();
    } finally {
      vi.unstubAllGlobals();
    }
  });
});

const party = `owner::1220${'a'.repeat(64)}`;
const recipient = `recipient::1220${'b'.repeat(64)}`;
const nextParty = `new-owner::1220${'c'.repeat(64)}`;
const owner: Owner = {
  domain_id: 'sync',
  contract: {
    contract_id: 'owner-cid',
    template_id: 'amulet:Splice.Amulet.SvRightsOwner:SvRightsOwner',
    created_event_blob: 'owner-blob',
    payload: {
      dso: 'dso',
      name: 'Owner A',
      info: {
        rightsOwnerParty: party,
        svNodeAssignments: {
          stableId: {
            svNodeName: 'Node A',
            rewardWeight: '9007199254740993',
            escrowBeneficiaries: [{ beneficiary: recipient, rewardWeight: '3' }],
            beneficiaries: [{ beneficiary: recipient, rewardRatio: '0.1000000001' }],
            defaultBeneficiary: party,
          },
        },
      },
    },
  },
};

describe('rights owner changes', () => {
  it('counts shared nodes once and totals the full integer weights', () => {
    expect(summarize([owner, { ...owner }])).toEqual({
      nodes: 1,
      assignments: 2,
      weight: 18014398509481986n,
      beneficiaryPercent: '10.00000001',
    });
  });

  it('weights the sum of beneficiary ratios by each assignment’s reward weight', () => {
    const weightedOwner = structuredClone(owner);
    const assignments = weightedOwner.contract.payload.info.svNodeAssignments;
    assignments.stableId.rewardWeight = '300';
    assignments.stableId.beneficiaries = [
      { beneficiary: recipient, rewardRatio: '0.2' },
      { beneficiary: nextParty, rewardRatio: '0.3' },
    ];
    assignments.secondId = {
      ...assignments.stableId,
      svNodeName: 'Node B',
      rewardWeight: '100',
      beneficiaries: [{ beneficiary: recipient, rewardRatio: '1.0' }],
    };
    assignments.zeroWeight = { ...assignments.stableId, rewardWeight: '0', beneficiaries: [] };
    expect(summarize([weightedOwner]).beneficiaryPercent).toBe('62.5');
  });

  it('reports zero for a positive weight with no beneficiaries and omits the percentage at zero weight', () => {
    const emptyOwner = structuredClone(owner);
    const assignment = emptyOwner.contract.payload.info.svNodeAssignments.stableId;
    assignment.beneficiaries = [];
    expect(summarize([emptyOwner]).beneficiaryPercent).toBe('0');
    assignment.rewardWeight = '0';
    assignment.escrowBeneficiaries = [];
    expect(summarize([emptyOwner]).beneficiaryPercent).toBeUndefined();
    expect(summarize([]).beneficiaryPercent).toBeUndefined();
  });

  it('preserves fractional precision and read-only assignment data', () => {
    const draft = createDraft(owner);
    expect(totalPercent(draft.assignments.stableId.beneficiaries)).toBe('10.00000001');
    draft.assignments.stableId.beneficiaries[0].percent = '23.45678901';
    const result = changes(owner, draft);
    expect(result.newInfo.svNodeAssignments.stableId).toEqual({
      ...owner.contract.payload.info.svNodeAssignments.stableId,
      beneficiaries: [{ beneficiary: recipient, rewardRatio: '0.2345678901' }],
    });
    expect(result.updatedAssignments).toEqual(['stableId']);
  });

  it('rejects stale drafts, duplicate parties and an excess total at ledger precision', () => {
    const draft = createDraft(owner);
    expect(() => changes(owner, { ...draft, contractId: 'stale' })).toThrow(
      'changed on the ledger'
    );
    draft.assignments.stableId.beneficiaries.push({ beneficiary: recipient, percent: '90' });
    expect(() => changes(owner, draft)).toThrow('only once');
    draft.assignments.stableId.beneficiaries[1].beneficiary = nextParty;
    expect(() => changes(owner, draft)).toThrow('Total beneficiary weight');
  });

  it('warns when changing either of the matching default beneficiary and owner fields', () => {
    const draft = createDraft(owner);
    expect(changes(owner, { ...draft, rightsOwnerParty: nextParty }).warnings).toEqual(['Node A']);
    draft.assignments.stableId.defaultBeneficiary = recipient;
    expect(changes(owner, draft).warnings).toEqual(['Node A']);
  });

  it('submits the beneficiary and party exercises in order under the current wallet party', () => {
    const draft = createDraft(owner);
    draft.assignments.stableId.defaultBeneficiary = recipient;
    draft.rightsOwnerParty = nextParty;
    const update = changes(owner, draft);
    const rules = {
      domain_id: 'sync',
      contract: {
        contract_id: 'rules-cid',
        template_id: 'governance:Splice.DsoRules:DsoRules',
        created_event_blob: 'rules-blob',
      },
    };
    expect(transaction(owner, rules, update)).toMatchObject({
      actAs: [party],
      synchronizerId: 'sync',
      commands: [
        {
          ExerciseCommand: {
            contractId: 'rules-cid',
            choice: 'DsoRules_UpdateSvRightsOwnerBeneficiaries',
            choiceArgument: {
              name: 'Owner A',
              rightsOwnerParty: party,
              baseInfo: update.base,
              newInfo: update.newInfo,
            },
          },
        },
        {
          ExerciseCommand: {
            contractId: 'rules-cid',
            choice: 'DsoRules_UpdateSvRightsOwnerParty',
            choiceArgument: {
              name: 'Owner A',
              currentRightsOwnerParty: party,
              newRightsOwnerParty: nextParty,
            },
          },
        },
      ],
      disclosedContracts: [
        { contractId: 'rules-cid', createdEventBlob: 'rules-blob' },
        { contractId: 'owner-cid', createdEventBlob: 'owner-blob' },
      ],
    });
    expect(() => transaction(owner, { ...rules, domain_id: 'other-sync' }, update)).toThrow(
      'same synchronizer'
    );
  });
});

describe('Scan Proxy', () => {
  it('uses the validator bearer token and distinguishes no owners from an error', async () => {
    const mock = vi
      .spyOn(globalThis, 'fetch')
      .mockResolvedValueOnce(Response.json({ sv_rights_owners: [owner] }))
      .mockResolvedValueOnce(Response.json({ sv_rights_owners: [] }))
      .mockResolvedValueOnce(Response.json({ error: 'Unknown route' }, { status: 404 }))
      .mockResolvedValueOnce(new Response(null, { status: 401 }));
    try {
      const proxy = createScanProxy('https://validator.example/api/validator', 'token');
      expect(await proxy.owners(party)).toEqual([owner]);
      expect(mock).toHaveBeenCalledWith(
        `https://validator.example/api/validator/v0/scan-proxy/sv-rights-owners/by-party/${encodeURIComponent(party)}`,
        expect.objectContaining({
          headers: expect.objectContaining({ Authorization: 'Bearer token' }),
        })
      );
      expect(await proxy.owners(party)).toEqual([]);
      await expect(proxy.owners(party)).rejects.toThrow('HTTP 404');
      await expect(proxy.owners(party)).rejects.toThrow('HTTP 401');
    } finally {
      mock.mockRestore();
    }
  });

  it('uses the Scan Proxy ANS routes and passes cancellation to fetch', async () => {
    const path = 'https://validator.example/api/validator';
    const name = 'owner & co';
    const entry = { name, user: party };
    const { signal } = new AbortController();
    const mock = vi
      .spyOn(globalThis, 'fetch')
      .mockResolvedValueOnce(Response.json({ entries: [entry] }))
      .mockResolvedValueOnce(Response.json({ entry }))
      .mockResolvedValueOnce(Response.json({ error: 'Unknown name' }, { status: 404 }));
    try {
      const proxy = createScanProxy(path, 'token');
      await expect(proxy.search(name, signal)).resolves.toEqual([entry]);
      await expect(proxy.lookup(name, signal)).resolves.toEqual(entry);
      await expect(proxy.lookup(name, signal)).resolves.toBeNull();
      const [searchUrl, searchOptions] = mock.mock.calls[0];
      const url = new URL(String(searchUrl));
      expect(url.origin + url.pathname).toBe(`${path}/v0/scan-proxy/ans-entries`);
      expect(Object.fromEntries(url.searchParams)).toEqual({ name_prefix: name, page_size: '20' });
      expect(searchOptions?.signal).toBe(signal);
      expect(mock).toHaveBeenNthCalledWith(
        2,
        `${path}/v0/scan-proxy/ans-entries/by-name/${encodeURIComponent(name)}`,
        expect.objectContaining({ signal })
      );
    } finally {
      mock.mockRestore();
    }
  });

  it('reads the DSO rules and preserves the fields needed to disclose the contract', async () => {
    const path = 'https://validator.example/api/validator';
    const dsoRules = {
      domain_id: 'sync',
      contract: {
        contract_id: 'rules-cid',
        template_id: 'governance:Splice.DsoRules:DsoRules',
        created_event_blob: 'rules-blob',
      },
    };
    const response = { dso_party_id: 'dso', dso_rules: dsoRules };
    const mock = vi.spyOn(globalThis, 'fetch').mockResolvedValueOnce(Response.json(response));
    try {
      await expect(createScanProxy(path, 'token').rules()).resolves.toEqual(response);
      expect(mock).toHaveBeenCalledWith(
        `${path}/v1/scan-proxy/dso`,
        expect.objectContaining({
          headers: expect.objectContaining({ Authorization: 'Bearer token' }),
        })
      );
    } finally {
      mock.mockRestore();
    }
  });

  it.each([200, 404])(
    'reports a misrouted HTML response with status %i',
    async (status: number) => {
      const mock = vi.spyOn(globalThis, 'fetch').mockResolvedValueOnce(
        new Response('<!doctype html><title>SV Rights Owner</title>', {
          status,
          headers: { 'Content-Type': 'text/html; charset=utf-8' },
        })
      );
      try {
        const proxy = createScanProxy('https://validator.example/api/validator', 'token');
        await expect(proxy.owners(party)).rejects.toThrow('Validator URL returned an HTML page');
      } finally {
        mock.mockRestore();
      }
    }
  );
});

describe('reviewing rights owner changes', () => {
  function renderReview(current: Owner, draft: Draft) {
    return renderToStaticMarkup(
      createElement(Review, {
        owner: current,
        draft,
        submitting: false,
        back: vi.fn(),
        confirm: vi.fn(),
      })
    );
  }

  it('highlights changed values and puts the bold percentages before the beneficiary party ID', () => {
    const removedParty = `removed::1220${'d'.repeat(64)}`;
    const unchangedParty = `unchanged::1220${'e'.repeat(64)}`;
    const addedParty = `added::1220${'f'.repeat(64)}`;
    const current = structuredClone(owner);
    current.contract.payload.info.svNodeAssignments.stableId.beneficiaries.push(
      { beneficiary: removedParty, rewardRatio: '0.2' },
      { beneficiary: unchangedParty, rewardRatio: '0.3000000000' }
    );
    const draft = createDraft(current);
    draft.rightsOwnerParty = nextParty;
    draft.assignments.stableId.defaultBeneficiary = recipient;
    draft.assignments.stableId.beneficiaries = [
      { beneficiary: recipient, percent: '12.5' },
      { beneficiary: unchangedParty, percent: '30.0' },
      { beneficiary: addedParty, percent: '8' },
    ];

    const html = renderReview(current, draft);

    expect(html).toContain(`Before</span>${party}`);
    expect(html).toContain(`After</span>${nextParty}`);
    expect(html).toContain('<h3>Default beneficiary</h3>');
    expect(html).toContain(`After</span>${recipient}`);
    expect(html).toContain('Before</span><strong>10.00000001%</strong>');
    expect(html).toContain(
      `After</span><strong>12.5%</strong></div></div><span class="party-id">${recipient}</span>`
    );
    expect(html).toContain('Removed</span><strong>20%</strong>');
    expect(html).toContain(removedParty);
    expect(html).toContain('Added</span><strong>8%</strong>');
    expect(html).toContain(addedParty);
    expect(html).not.toContain(unchangedParty);
    expect(html).not.toContain('Position');
    expect(html).toContain('Verify whether the other field needs to change as well.');
  });

  it('shows old and new list positions for a reorder-only change', () => {
    const current = structuredClone(owner);
    current.contract.payload.info.svNodeAssignments.stableId.beneficiaries.push({
      beneficiary: nextParty,
      rewardRatio: '0.2',
    });
    const draft = createDraft(current);
    draft.assignments.stableId.beneficiaries.reverse();

    const html = renderReview(current, draft);

    expect(html).toContain('Before</span><strong>10.00000001%</strong><span>Position 1</span>');
    expect(html).toContain('After</span><strong>10.00000001%</strong><span>Position 2</span>');
    expect(html).not.toContain('Default beneficiary');
    expect(html).not.toContain('Rights owner party');
  });
});
