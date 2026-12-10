// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import { Contract, PollingStrategy } from '@canton-network/splice-common-frontend-utils';
import { useQuery, UseQueryResult } from '@tanstack/react-query';

import { VoteRequest } from '@daml.js/splice-dso-governance/lib/Splice/DsoRules/module';
import { ContractId } from '@daml/types';

import {
  GovernanceReadClient,
  useGovernanceReadClient,
} from '../contexts/GovernanceReadClientContext';
import { useConfigPollInterval } from '../utils';
import { retryOnRateLimit, retryQuery } from '@canton-network/splice-common-frontend';

export const isVoteRequestNotFound = (error: unknown): boolean => {
  const response = error as { code?: unknown; status?: unknown } | null;
  return response?.code === 404 || response?.status === 404;
};

export async function fetchVoteRequest(
  lookup: GovernanceReadClient['lookupDsoRulesVoteRequest'],
  contractId: ContractId<VoteRequest>
): Promise<Contract<VoteRequest>> {
  const request = await lookup(contractId);
  return Contract.decodeOpenAPI(request.dso_rules_vote_request, VoteRequest);
}

export const useVoteRequest = (
  contractId: ContractId<VoteRequest>,
  retry: boolean = true,
  poll: boolean = true
): UseQueryResult<Contract<VoteRequest>> => {
  const { lookupDsoRulesVoteRequest } = useGovernanceReadClient();
  const pollInterval = useConfigPollInterval();
  const lookup = () => fetchVoteRequest(lookupDsoRulesVoteRequest, contractId);

  return useQuery({
    queryKey: ['listDsoRulesVoteRequests', contractId],
    queryFn: lookup,
    retry: retry ? retryQuery : retryOnRateLimit,
    refetchInterval: poll ? pollInterval : PollingStrategy.NONE,
  });
};
