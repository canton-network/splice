// Copyright © Splice contributors

import { useQuery, UseQueryResult } from '@tanstack/react-query';

import { useGovernanceReadClient } from '../contexts/GovernanceReadClientContext';

export const useVoteRequestResultsCount = (): UseQueryResult<number> => {
  const { countVoteRequestResults } = useGovernanceReadClient();
  return useQuery({
    queryKey: ['voteRequestResultsCount'],
    queryFn: async () => {
      const [effective, notAccepted] = await Promise.all([
        countVoteRequestResults(true, new Date().toISOString()),
        countVoteRequestResults(false),
      ]);
      return effective.count + notAccepted.count;
    },
  });
};
