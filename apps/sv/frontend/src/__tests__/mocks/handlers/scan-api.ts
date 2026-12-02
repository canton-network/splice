// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import { dsoInfoHandler } from '@canton-network/splice-common-test-handlers';
import { http, HttpHandler, HttpResponse } from 'msw';
import {
  FeatureSupportResponse,
  GetOpenAndIssuingMiningRoundsResponse,
  GetPartyToParticipantResponseV1,
  ListAmuletPriceVotesResponse,
  ListDsoRulesVoteRequestsResponse,
  ListFeaturedAppRightsResponse,
  ListVoteRequestByTrackingCidResponse,
  LookupDsoRulesVoteRequestResponse,
  LookupFeaturedAppRightResponse,
  PreviousSvRewardWeightResponse,
} from '@canton-network/scan-openapi';

import { amuletPriceVotes, openAndIssuingMiningRounds } from '../amulet-price';
import { voteRequest, voteRequests } from '../constants';
import { voteResultsHandlers } from './vote-results';

/** Scan-side counterparts of the governance read endpoints mocked in `sv-api.ts`, serving the same data. */
export const buildScanMock = (scanUrl: string): HttpHandler[] => [
  dsoInfoHandler(scanUrl),

  http.get(`${scanUrl}/v0/feature-support`, () => {
    return HttpResponse.json<FeatureSupportResponse>({});
  }),

  http.get(`${scanUrl}/v0/admin/sv/voterequests`, () => {
    return HttpResponse.json<ListDsoRulesVoteRequestsResponse>(voteRequests);
  }),

  http.get(`${scanUrl}/v0/voterequests/:id`, ({ params }) => {
    const { id } = params;
    return HttpResponse.json<LookupDsoRulesVoteRequestResponse>({
      dso_rules_vote_request: voteRequests.dso_rules_vote_requests.filter(
        vr => vr.contract_id === id
      )[0],
    });
  }),

  http.post(`${scanUrl}/v0/voterequest`, () => {
    return HttpResponse.json<ListVoteRequestByTrackingCidResponse>(voteRequest);
  }),

  ...voteResultsHandlers(scanUrl),

  http.post(`${scanUrl}/v0/admin/sv/previous-sv-reward-weight`, () => {
    return HttpResponse.json<PreviousSvRewardWeightResponse>({});
  }),

  http.get(`${scanUrl}/v0/amulet-price/votes`, () => {
    return HttpResponse.json<ListAmuletPriceVotesResponse>(amuletPriceVotes);
  }),

  http.post(`${scanUrl}/v0/open-and-issuing-mining-rounds`, () => {
    return HttpResponse.json<GetOpenAndIssuingMiningRoundsResponse>(openAndIssuingMiningRounds);
  }),

  http.get(`${scanUrl}/v0/featured-apps/by-contract-id/:contractId`, () => {
    return HttpResponse.json<LookupFeaturedAppRightResponse>({});
  }),

  http.get(`${scanUrl}/v0/featured-apps/by-provider/:providerPartyId`, () => {
    return HttpResponse.json<ListFeaturedAppRightsResponse>({
      featured_apps: [
        {
          template_id: 'pkg:Splice.Amulet:FeaturedAppRight',
          contract_id: 'featured-app-right-cid',
          payload: {},
          created_event_blob: '',
          created_at: '2026-01-01T00:00:00Z',
        },
      ],
    });
  }),

  http.get(`${scanUrl}/v1/domains/:domainId/parties/:partyId/participant-id`, ({ params }) => {
    return String(params.partyId).startsWith('unknown')
      ? HttpResponse.json({ error: 'No participant id found' }, { status: 404 })
      : HttpResponse.json<GetPartyToParticipantResponseV1>({
          participant_ids: ['PAR::participant::1220abc'],
        });
  }),
];
