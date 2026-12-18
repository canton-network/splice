// Copyright © Splice contributors

import { useTokenMetadataClient } from '../api/TokenMetadataClientContext';
import { useQuery, UseQueryResult } from '@tanstack/react-query';
import { Instrument } from '@canton-network/token-metadata-openapi';

export const useAmuletMetadata = (): UseQueryResult<Instrument> => {
  const metadataClient = useTokenMetadataClient();
  return useQuery({
    queryKey: ['useAmuletMetadata'],
    queryFn: async () => {
      return await metadataClient.getInstrument('Amulet');
    },
  });
};
