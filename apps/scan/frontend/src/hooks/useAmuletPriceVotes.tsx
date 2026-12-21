// Copyright © Splice contributors
import { AmuletPriceVote as APVModel } from '@canton-network/splice-common-frontend';
import { Contract } from '@canton-network/splice-common-frontend-utils';
import { useScanClient } from '@canton-network/splice-common-frontend/scan-api';
import { useQuery, UseQueryResult } from '@tanstack/react-query';

import { AmuletPriceVote } from '@daml.js/splice-dso-governance/lib/Splice/DSO/AmuletPrice';

export const useAmuletPriceVotes = (): UseQueryResult<APVModel[]> => {
  const scanClient = useScanClient();
  return useQuery({
    queryKey: ['listAmuletPriceVotes'],
    queryFn: async () => {
      const { amulet_price_votes } = await scanClient.listAmuletPriceVotes();

      return amulet_price_votes
        .map(v => Contract.decodeOpenAPI(v, AmuletPriceVote))
        .map(vote => ({
          sv: vote.payload.sv,
          amuletPrice: vote.payload.amuletPrice,
          lastUpdatedAt: new Date(vote.payload.lastUpdatedAt),
        }));
    },
  });
};
