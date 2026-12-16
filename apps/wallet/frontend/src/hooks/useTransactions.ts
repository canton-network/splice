// Copyright © Splice contributors
import { InfiniteData, useInfiniteQuery, UseInfiniteQueryResult } from '@tanstack/react-query';

import { useWalletClient } from '../contexts/WalletServiceContext';
import { Transaction } from '../models/models';
import { usePrimaryParty } from './usePrimaryParty';

export const useTransactions: () => UseInfiniteQueryResult<InfiniteData<Transaction[]>> = () => {
  const { listTransactions } = useWalletClient();
  const primaryPartyId = usePrimaryParty();

  return useInfiniteQuery({
    queryKey: ['transactions', primaryPartyId],
    queryFn: async ({ pageParam }) => {
      const txs = await listTransactions(pageParam === '' ? undefined : pageParam);
      // react-query requires us to return undefined here to show that no more data is available
      return txs.length === 0 ? undefined : txs;
    },
    initialPageParam: '',
    getNextPageParam: lastPage => {
      return lastPage && lastPage[lastPage.length - 1].id;
    },
  });
};
