// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import dayjs from 'dayjs';
import { http, HttpHandler, HttpResponse, PathParams } from 'msw';
import { CountVoteResultsResponseV1 } from '@canton-network/scan-openapi';

import { voteResultsAmuletRules, voteResultsDsoRules } from '../constants';

// The JSON bodies of the requests and responses: the generated types have `Date` timestamps.
type Filters = {
  action_name?: string;
  accepted?: boolean;
  requester?: string;
  effective_from?: string;
  effective_to?: string;
};
type ListRequest = { filters?: Filters; page_size: number; page_token?: string };
type ListResponse = {
  vote_results: {
    record_time: string;
    synchronizer_id: string;
    update_id: string;
    event_number: number;
    dso_rules_contract_id: string;
    vote_result: object;
  }[];
  next_page_token?: string;
};

// eslint-disable-next-line @typescript-eslint/no-explicit-any
type VoteResult = any;

const matching = (filters: Filters = {}): VoteResult[] =>
  voteResultsAmuletRules.dso_rules_vote_results
    .concat(voteResultsDsoRules.dso_rules_vote_results)
    .filter((r: VoteResult) => {
      const accepted = r.outcome.tag === 'VRO_Accepted';
      // Only accepted vote results have an effectiveAt, and only those match the date filters.
      const effectiveAt = accepted ? dayjs(r.outcome.value.effectiveAt) : undefined;
      return (
        (filters.action_name === undefined ||
          JSON.stringify(r.request.action).includes(filters.action_name)) &&
        (filters.requester === undefined || r.request.requester.includes(filters.requester)) &&
        (filters.accepted === undefined || filters.accepted === accepted) &&
        (filters.effective_from === undefined ||
          (effectiveAt !== undefined && !effectiveAt.isBefore(dayjs(filters.effective_from)))) &&
        (filters.effective_to === undefined ||
          (effectiveAt !== undefined && !effectiveAt.isAfter(dayjs(filters.effective_to))))
      );
    });

/**
 * Handlers for Scan's `POST /v1/vote-results` and `POST /v1/vote-results/count`, serving the
 * same vote results as the `/v0` handlers in `vote-results.ts`.
 */
export const voteResultsV1Handlers = (scanUrl: string): HttpHandler[] => [
  http.post<PathParams, ListRequest>(`${scanUrl}/v1/vote-results`, async ({ request }) => {
    const { filters, page_size, page_token } = await request.json();
    const start = page_token === undefined ? 0 : Number(page_token);
    const page = matching(filters).slice(start, start + page_size);
    return HttpResponse.json<ListResponse>({
      vote_results: page.map((vote_result, i) => ({
        record_time: vote_result.completedAt,
        synchronizer_id: 'global-domain::1220mock',
        update_id: `update-${start + i}`,
        event_number: 0,
        dso_rules_contract_id: 'dso-rules-cid',
        vote_result,
      })),
      // Like Scan: every page that is not empty has a cursor, even the last one.
      ...(page.length > 0 ? { next_page_token: String(start + page.length) } : {}),
    });
  }),

  http.post<PathParams, Filters>(`${scanUrl}/v1/vote-results/count`, async ({ request }) => {
    const filters = await request.json();
    return HttpResponse.json<CountVoteResultsResponseV1>({ count: matching(filters).length });
  }),
];
