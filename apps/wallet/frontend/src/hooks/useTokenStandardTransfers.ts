// Copyright © Splice contributors
import { Contract } from '@canton-network/splice-common-frontend-utils';
import { useQuery, UseQueryResult } from '@tanstack/react-query';

import { AmuletTransferInstruction } from '@daml.js/splice-amulet/lib/Splice/AmuletTransferInstruction';

import { useWalletClient } from '../contexts/WalletServiceContext';

export const useTokenStandardTransfers = (): UseQueryResult<
  Contract<AmuletTransferInstruction>[]
> => {
  const { listTokenStandardTransfers } = useWalletClient();

  return useQuery({
    queryKey: ['listTokenStandardTransfers'],
    queryFn: async () => {
      const { transfers } = await listTokenStandardTransfers();
      return transfers;
    },
  });
};
