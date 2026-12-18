// Copyright © Splice contributors
import { PollingStrategy } from '@canton-network/splice-common-frontend-utils';
import { useQuery, UseQueryResult } from '@tanstack/react-query';

import { useSplitwellClient } from '../../contexts/SplitwellServiceContext';

export const useProviderPartyId = (): UseQueryResult<string> => {
  const splitwellClient = useSplitwellClient();

  return useQuery({
    refetchInterval: PollingStrategy.NONE,
    queryKey: ['providerPartyId'],
    queryFn: async () => {
      const response = await splitwellClient.getProviderPartyId();
      return response.provider_party_id;
    },
  });
};
