// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import { dsoInfoHandler } from '@canton-network/splice-common-test-handlers';
import { http, HttpHandler, HttpResponse } from 'msw';
import {
  FeatureSupportResponse,
  GetOpenAndIssuingMiningRoundsResponse,
  GetPartyToParticipantResponseV1,
  ListAmuletPriceVotesResponse,
  ListFeaturedAppRightsResponse,
  ListVoteRequestsResponseV1,
  LookupFeaturedAppRightResponse,
  LookupVoteRequestResponseV1,
  PreviousSvRewardWeightResponse,
} from '@canton-network/scan-openapi';

import { amuletPriceVotes, openAndIssuingMiningRounds } from '../amulet-price';
import { voteRequests } from '../constants';
import { voteResultsV1Handlers } from './vote-results-v1';

const trackingCidOf = (voteRequest: { contract_id: string; payload: unknown }): string =>
  (voteRequest.payload as { trackingCid?: string | null }).trackingCid ?? voteRequest.contract_id;

/** Scan-side counterparts of the governance read endpoints mocked in `sv-api.ts`, serving the same data. */
export const buildScanMock = (scanUrl: string): HttpHandler[] => [
  dsoInfoHandler(scanUrl),

  http.get(`${scanUrl}/v0/feature-support`, () => {
    return HttpResponse.json<FeatureSupportResponse>({});
  }),

  http.get(`${scanUrl}/v1/vote-requests`, () => {
    return HttpResponse.json<ListVoteRequestsResponseV1>({
      vote_requests: voteRequests.dso_rules_vote_requests,
    });
  }),

  http.get(`${scanUrl}/v1/vote-requests/:trackingCid`, ({ params }) => {
    const found = voteRequests.dso_rules_vote_requests.find(
      vr => trackingCidOf(vr) === params.trackingCid
    );
    return found
      ? HttpResponse.json<LookupVoteRequestResponseV1>({ vote_request: found })
      : HttpResponse.json({ error: 'No open vote request found' }, { status: 404 });
  }),

  ...voteResultsV1Handlers(scanUrl),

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
