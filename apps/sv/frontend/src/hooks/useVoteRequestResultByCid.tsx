// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

import { ContractId } from '@daml/types';
import {
  DsoRules_CloseVoteRequestResult,
  VoteRequest,
} from '@daml.js/splice-dso-governance/lib/Splice/DsoRules';
import { Contract, PollingStrategy } from '@canton-network/splice-common-frontend-utils';
import { retryOnRateLimit, retryQuery } from '@canton-network/splice-common-frontend';
import { useQuery, useQueryClient } from '@tanstack/react-query';

import {
  GovernanceReadClient,
  useGovernanceReadClient,
  VoteResultsPageToken,
} from '../contexts/GovernanceReadClientContext';
import { useConfigPollInterval, useDappModeConfig } from '../utils';
import { findByContractId, isValidContractId } from '../utils/proposalSearch';
import { fetchVoteResultsPage } from './useListVoteRequests';
import { fetchVoteRequest, isVoteRequestNotFound } from './useVoteRequest';

const MAX_HISTORY_ATTEMPTS = 5;

interface VoteRequestLookupResult {
  voteRequest?: Contract<VoteRequest>;
  voteResult?: DsoRules_CloseVoteRequestResult;
  hasVoteRequest: boolean;
  hasVoteResult: boolean;
  isPending: boolean;
  isUnavailable: boolean;
  awaitingClosedResult: boolean;
  retry: () => void;
}

type ProposalLookup =
  | { status: 'open'; voteRequest: Contract<VoteRequest> }
  | {
      status: 'closed';
      voteResult: DsoRules_CloseVoteRequestResult;
      voteRequest?: Contract<VoteRequest>;
    }
  | {
      status: 'waiting';
      attempts: number;
      closedRequest?: Contract<VoteRequest>;
      historyFailed?: boolean;
    };

async function findClosedVote(
  listVoteRequestResults: GovernanceReadClient['listVoteRequestResults'],
  contractId: ContractId<VoteRequest>,
  signal: AbortSignal
) {
  let voteResult: DsoRules_CloseVoteRequestResult | undefined;
  const buckets = await Promise.allSettled(
    [true, false].map(async accepted => {
      let pageToken: VoteResultsPageToken | undefined;
      while (!voteResult && !signal.aborted) {
        const page = await fetchVoteResultsPage(listVoteRequestResults, accepted, pageToken);
        voteResult ??= findByContractId(
          page.results,
          contractId,
          result => result.request.trackingCid
        );
        pageToken = page.nextPageToken;
        if (!pageToken) break;
      }
    })
  );
  return { voteResult, historyFailed: buckets.some(bucket => bucket.status === 'rejected') };
}

function canRecover(data: ProposalLookup, recheckActive: boolean): boolean {
  return (
    data.status === 'waiting' &&
    data.attempts < MAX_HISTORY_ATTEMPTS &&
    (recheckActive || !!data.closedRequest || !!data.historyFailed)
  );
}

//TODO(#1208): Move this logic to the backend and expose via a new endpoint
export function useVoteRequestResultByCid(
  contractId: ContractId<VoteRequest>
): VoteRequestLookupResult {
  const { lookupDsoRulesVoteRequest, listVoteRequestResults } = useGovernanceReadClient();
  const pollInterval = useConfigPollInterval();
  const isDapp = useDappModeConfig() !== undefined;
  const recheckActive = isDapp && isValidContractId(contractId);
  const client = useQueryClient();
  const queryKey = ['listDsoRulesVoteRequests', contractId, 'details', recheckActive] as const;
  const fetchActive = () => fetchVoteRequest(lookupDsoRulesVoteRequest, contractId);
  const fetchHistory = (signal: AbortSignal) =>
    isValidContractId(contractId)
      ? findClosedVote(listVoteRequestResults, contractId, signal)
      : { voteResult: undefined, historyFailed: false };

  const lookup = useQuery({
    queryKey,
    queryFn: async ({ queryKey, signal }): Promise<ProposalLookup> => {
      const [, , , recheckActive] = queryKey;
      const previous = client.getQueryData<ProposalLookup>(queryKey);
      if (previous?.status === 'closed') return previous;
      const waiting = previous?.status === 'waiting' ? previous : undefined;
      const closedRequest = waiting?.closedRequest;
      const attempts = waiting && canRecover(waiting, recheckActive) ? waiting.attempts : 0;

      if (!closedRequest && (attempts === 0 || recheckActive)) {
        try {
          return {
            status: 'open',
            voteRequest: await fetchActive(),
          };
        } catch (error) {
          if (!isVoteRequestNotFound(error)) {
            if (!waiting) throw error;
            // The active lookup is still inconclusive. Check history within this attempt.
          } else if (previous?.status === 'open') {
            // Cache the transition before reading history so a delayed result cannot keep voting open.
            return { status: 'waiting', attempts: 0, closedRequest: previous.voteRequest };
          }
        }
      }

      const { voteResult, historyFailed } = await fetchHistory(signal);
      if (voteResult) return { status: 'closed', voteResult, voteRequest: closedRequest };

      return { status: 'waiting', closedRequest, attempts: attempts + 1, historyFailed };
    },
    enabled: ({ state }) =>
      !state.data || state.data.status === 'open' || canRecover(state.data, recheckActive),
    retry: (failureCount, error) => {
      const hasOpenData = client.getQueryData<ProposalLookup>(queryKey)?.status === 'open';
      return (hasOpenData ? retryOnRateLimit : retryQuery)(failureCount, error);
    },
    refetchOnMount: ({ state }) => state.data?.status === 'open',
    refetchOnWindowFocus: ({ state }) => state.data?.status === 'open',
    refetchOnReconnect: ({ state }) => state.data?.status === 'open',
    refetchInterval: ({ state }) => {
      const data = state.data;
      return data && (data.status === 'open' || canRecover(data, recheckActive))
        ? pollInterval
        : PollingStrategy.NONE;
    },
  });

  const data = lookup.data;
  const hasVoteRequest = data?.status === 'open';
  const hasVoteResult = data?.status === 'closed';

  return {
    voteRequest: data?.status === 'waiting' ? data.closedRequest : data?.voteRequest,
    voteResult: hasVoteResult ? data.voteResult : undefined,
    hasVoteRequest,
    hasVoteResult,
    isPending:
      lookup.isPending ||
      (!hasVoteRequest && lookup.isFetching) ||
      (data !== undefined &&
        canRecover(data, recheckActive) &&
        !lookup.isError &&
        pollInterval > 0),
    isUnavailable: lookup.isError || (data?.status === 'waiting' && !!data.historyFailed),
    awaitingClosedResult: data?.status === 'waiting' && data.closedRequest !== undefined,
    retry: () => void lookup.refetch(),
  };
}
