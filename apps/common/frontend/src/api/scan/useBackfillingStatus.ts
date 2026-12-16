// Copyright © Splice contributors
import { useQuery, UseQueryResult } from '@tanstack/react-query';

import { useScanClient } from './ScanClientContext';

const useGetBackfillingStatus = (): UseQueryResult<boolean> => {
  const scanClient = useScanClient();

  return useQuery({
    queryKey: ['scan-api', 'getBackfillingStatus'],
    queryFn: async () => {
      const response = await scanClient.getBackfillingStatus();
      return response.complete;
    },
  });
};

export default useGetBackfillingStatus;
