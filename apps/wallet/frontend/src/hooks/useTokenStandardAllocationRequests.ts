// Copyright © Splice contributors
import { Contract } from '@canton-network/splice-common-frontend-utils';
import { useQuery, UseQueryResult } from '@tanstack/react-query';

import { useWalletClient, AllocationRequest } from '../contexts/WalletServiceContext';

export const useTokenStandardAllocationRequests = (): UseQueryResult<
  Contract<AllocationRequest>[]
> => {
  const { listAllocationRequests } = useWalletClient();

  return useQuery({
    queryKey: ['listAllocationRequests'],
    queryFn: async () => {
      return await listAllocationRequests();
    },
  });
};
