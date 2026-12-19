// Copyright © Splice contributors
import { Contract } from '@canton-network/splice-common-frontend-utils';
import { useQuery, UseQueryResult } from '@tanstack/react-query';

import { AmuletAllocation, useWalletClient } from '../contexts/WalletServiceContext';

export const useAmuletAllocations = (): UseQueryResult<Contract<AmuletAllocation>[]> => {
  const { listAmuletAllocations } = useWalletClient();

  return useQuery({
    queryKey: ['listAmuletAllocations'],
    queryFn: async () => {
      return await listAmuletAllocations();
    },
  });
};
