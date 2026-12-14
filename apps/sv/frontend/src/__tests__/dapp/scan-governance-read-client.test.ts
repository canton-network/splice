// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import * as openapi from '@canton-network/scan-openapi';
import { DsoRules_CloseVoteRequestResult } from '@daml.js/splice-dso-governance/lib/Splice/DsoRules/module';
import { List } from '@daml/types';
import { http, HttpResponse } from 'msw';
import { describe, expect, test } from 'vitest';
import { GovernanceVoteResultsResponse } from '../../contexts/GovernanceReadClientContext';
import { scanGovernanceReadClient } from '../../dapp/scanGovernanceReadClient';
import { scanUrl, server } from '../setup/setup';
import {
  activeProposalCid,
  closedVoteCid,
  voteRequests,
  voteResultsAmuletRules,
  voteResultsDsoRules,
} from '../mocks/constants';

const client = scanGovernanceReadClient(
  new openapi.ScanApi(
    openapi.createConfiguration({ baseServer: new openapi.ServerConfiguration(scanUrl, {}) })
  )
);

describe('scanGovernanceReadClient', () => {
  test('dsoInfo has no viewer SV identity', async () => {
    const info = await client.getDsoInfo();
    // The mocked /v1/dso response carries the SV app's identity; the client must not pass it on.
    expect(info.sv_party_id).toBeUndefined();
    expect(info.sv_user).toBeUndefined();
    expect(info.dso_rules.contract.template_id).toContain('DsoRules');
  });
  test('lists vote requests', async () => {
    const r = await client.listDsoRulesVoteRequests();
    expect(r.dso_rules_vote_requests.map(c => c.contract_id)).toContain(activeProposalCid);
  });
  test('looks up a vote request by its tracking id', async () => {
    const r = await client.lookupDsoRulesVoteRequest(activeProposalCid);
    expect(r.dso_rules_vote_request.contract_id).toBe(activeProposalCid);
    await expect(client.lookupDsoRulesVoteRequest(closedVoteCid)).rejects.toThrow();
  });
  test('lists only the vote requests with the given tracking ids', async () => {
    const found = await client.listVoteRequestsByTrackingCid([activeProposalCid, closedVoteCid]);
    expect(found.vote_requests.map(c => c.contract_id)).toEqual([activeProposalCid]);
    const none = await client.listVoteRequestsByTrackingCid([closedVoteCid]);
    expect(none.vote_requests).toEqual([]);
  });
  test('finds a vote request that was voted on by its tracking id, not its contract id', async () => {
    const [first, ...others] = voteRequests.dso_rules_vote_requests;
    const voted = {
      ...first,
      contract_id: 'cid-after-a-vote',
      payload: { ...(first.payload as object), trackingCid: first.contract_id },
    };
    server.use(
      http.get(`${scanUrl}/v1/vote-requests`, () =>
        HttpResponse.json({ vote_requests: [voted, ...others] })
      )
    );
    const byTrackingCid = await client.listVoteRequestsByTrackingCid([first.contract_id]);
    expect(byTrackingCid.vote_requests.map(c => c.contract_id)).toEqual(['cid-after-a-vote']);
    const byContractId = await client.listVoteRequestsByTrackingCid(['cid-after-a-vote']);
    expect(byContractId.vote_requests).toEqual([]);
  });
  test('vote results in the ledger_api_json encoding decode', async () => {
    // ledger_api_json omits record fields that are null at the end of a record.
    const withoutNulls = JSON.parse(
      JSON.stringify(voteResultsDsoRules.dso_rules_vote_results[1], (_, v) =>
        v === null ? undefined : v
      )
    );
    expect(withoutNulls.request).not.toHaveProperty('trackingCid');
    server.use(
      http.post(`${scanUrl}/v1/vote-results`, () =>
        HttpResponse.json({
          vote_results: [
            {
              record_time: '2024-10-01T22:10:01.253341Z',
              synchronizer_id: 'global-domain::1220mock',
              update_id: 'update-0',
              event_number: 0,
              dso_rules_contract_id: 'dso-rules-cid',
              vote_result: withoutNulls,
            },
          ],
        })
      )
    );
    const r = await client.listVoteRequestResults(1);
    const [decoded] = List(DsoRules_CloseVoteRequestResult).decoder.runWithException(
      r.dso_rules_vote_results
    );
    expect(decoded.request.trackingCid).toBeNull();
  });
  test('paginates vote results with the page token of the previous page', async () => {
    const all = voteResultsAmuletRules.dso_rules_vote_results.concat(
      voteResultsDsoRules.dso_rules_vote_results
    );
    const results: object[] = [];
    let pageToken: string | undefined = undefined;
    do {
      const page: GovernanceVoteResultsResponse = await client.listVoteRequestResults(
        2,
        undefined,
        undefined,
        undefined,
        undefined,
        undefined,
        pageToken
      );
      expect(page.dso_rules_vote_results.length).toBeLessThanOrEqual(2);
      results.push(...page.dso_rules_vote_results);
      pageToken = page.next_page_token;
    } while (pageToken !== undefined);
    // The vote results themselves, without the transaction data that Scan wraps them in.
    expect(results).toEqual(all);
  });
  test('filters vote results', async () => {
    const requests: unknown[] = [];
    // Records the request and leaves the response to the default handler.
    server.use(
      http.post(`${scanUrl}/v1/vote-results`, async ({ request }) => {
        requests.push(await request.clone().json());
      })
    );
    const r = await client.listVoteRequestResults(
      20,
      'SRARC_SetConfig',
      'Digital-Asset-2',
      '2024-09-01T00:00:00Z',
      '2024-09-30T00:00:00Z',
      true
    );
    expect(requests).toEqual([
      {
        filters: {
          action_name: 'SRARC_SetConfig',
          requester: 'Digital-Asset-2',
          effective_from: '2024-09-01T00:00:00.000Z',
          effective_to: '2024-09-30T00:00:00.000Z',
          accepted: true,
        },
        page_size: 20,
      },
    ]);
    expect(r.dso_rules_vote_results.length).toBeGreaterThan(0);
    for (const result of r.dso_rules_vote_results) {
      expect(DsoRules_CloseVoteRequestResult.decoder.runWithException(result).outcome.tag).toBe(
        'VRO_Accepted'
      );
    }
  });
  test('lists the featured app rights of a provider in the SV app response shape', async () => {
    const r = await client.listFeaturedAppRightsByProvider('provider::1220abc');
    expect(r.featured_app_rights.map(c => c.contract_id)).toEqual(['featured-app-right-cid']);
  });
  test('checks that a party is hosted on the active synchronizer', async () => {
    await expect(client.checkPartyIsHosted('hosted::1220abc')).resolves.toBeUndefined();
    await expect(client.checkPartyIsHosted('unknown::1220abc')).rejects.toThrow();
  });
  test('counts vote results', async () => {
    const acceptedCount = voteResultsAmuletRules.dso_rules_vote_results
      .concat(voteResultsDsoRules.dso_rules_vote_results)
      .filter(v => v.outcome.tag === 'VRO_Accepted').length;
    const r = await client.countVoteRequestResults(true);
    expect(r.count).toBe(acceptedCount);
  });
});
