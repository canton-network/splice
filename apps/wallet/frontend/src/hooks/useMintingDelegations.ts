// Copyright © Splice contributors
import { useQuery, UseQueryResult } from '@tanstack/react-query';

import { MintingDelegationWithStatus, useWalletClient } from '../contexts/WalletServiceContext';

export const useMintingDelegations = (): UseQueryResult<MintingDelegationWithStatus[]> => {
  const { listMintingDelegations } = useWalletClient();

  return useQuery({
    queryKey: ['listMintingDelegations'],
    queryFn: async () => {
      return await listMintingDelegations();
    },
  });
};
