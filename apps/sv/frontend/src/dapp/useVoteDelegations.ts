// Copyright © Splice contributors
import { useQuery, UseQueryResult } from '@tanstack/react-query';
import { useCallback } from 'react';

import { useDsoInfos } from '../contexts/SvContext';
import { Cip103Provider, WalletRequestError } from './cip103';
import {
  DelegatingSv,
  findVoteDelegations,
  toDelegatingSvs,
  VoteDelegationContract,
} from './voteDelegations';

/** The first element of the query key of `useVoteDelegations`, to invalidate its queries. */
export const VOTE_DELEGATIONS_QUERY_KEY = 'voteDelegations';

// Each read is a request to the user's wallet, and delegations change only when an SV operator
// changes its voter party; so read them less often than the app polls Scan.
const STALE_TIME_MS = 30_000;
const REFETCH_INTERVAL_MS = 60_000;

// Query keys must be serializable, so the key holds a number for each provider.
const providerIds = new WeakMap<Cip103Provider, number>();
let lastProviderId = 0;
const providerId = (provider: Cip103Provider | undefined): number | undefined => {
  if (provider === undefined) {
    return undefined;
  }
  let id = providerIds.get(provider);
  if (id === undefined) {
    id = ++lastProviderId;
    providerIds.set(provider, id);
  }
  return id;
};

// Other failures, such as a rejected or unsupported request, would fail again; retrying could
// even ask the user again.
const retryTransientFailures = (failureCount: number, error: WalletRequestError): boolean =>
  (error.kind === 'unavailable' || error.kind === 'timeout') && failureCount < 2;

// Reading again after the user declined would ask the user again, so the query then does not do that
// by itself.
const userDeclined = (query: { state: { error: WalletRequestError | null } }): boolean =>
  query.state.error?.kind === 'userRejected';

/**
 * The SVs the voter party holds vote delegations from, read through the connected CIP-103 wallet,
 * with each SV's status taken from the `DsoRules` on Scan.
 *
 * The query waits (pending, not fetching) until the provider, the voter party and the `DsoRules`
 * are there. An empty list means the party holds no delegations; a failure is a
 * `WalletRequestError`. The delegations are read again regularly, except after the user declined
 * that in the wallet: then `refetch` asks the wallet again. Pass the same provider object for as
 * long as the wallet stays connected: the delegations are cached for each provider object, so a new
 * object on every render would read them again on every render.
 */
export const useVoteDelegations = (
  provider: Cip103Provider | undefined,
  voterParty: string | undefined
): UseQueryResult<DelegatingSv[], WalletRequestError> => {
  const dsoRules = useDsoInfos().data?.dsoRules.payload;
  // Runs only on fetched delegations, and the query fetches only once the DsoRules are there.
  const select = useCallback(
    (delegations: VoteDelegationContract[]) => toDelegatingSvs(delegations, dsoRules!),
    [dsoRules]
  );
  return useQuery<VoteDelegationContract[], WalletRequestError, DelegatingSv[]>({
    queryKey: [VOTE_DELEGATIONS_QUERY_KEY, providerId(provider), voterParty],
    queryFn: () => findVoteDelegations(provider!, voterParty!),
    enabled: provider !== undefined && !!voterParty && dsoRules !== undefined,
    select,
    staleTime: STALE_TIME_MS,
    refetchInterval: query => (userDeclined(query) ? false : REFETCH_INTERVAL_MS),
    refetchOnWindowFocus: query => !userDeclined(query),
    refetchOnReconnect: query => !userDeclined(query),
    retry: retryTransientFailures,
  });
};
