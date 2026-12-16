// Copyright © Splice contributors
import { useQuery, UseQueryResult } from '@tanstack/react-query';

import {
  MintingDelegationProposalWithStatus,
  useWalletClient,
} from '../contexts/WalletServiceContext';

export const useMintingDelegationProposals = (): UseQueryResult<
  MintingDelegationProposalWithStatus[]
> => {
  const { listMintingDelegationProposals } = useWalletClient();

  return useQuery({
    queryKey: ['listMintingDelegationProposals'],
    queryFn: async () => {
      return await listMintingDelegationProposals();
    },
  });
};
