// Copyright © Splice contributors
import { useQuery, UseQueryResult } from '@tanstack/react-query';
import { useScanClient } from '@canton-network/splice-common-frontend/scan-api';

// eslint-disable-next-line @typescript-eslint/no-empty-object-type
export const useFeatureSupport = (): UseQueryResult<{}> => {
  const scanClient = useScanClient();
  return useQuery({
    queryKey: ['featureSupport'],
    queryFn: async () => {
      await scanClient.featureSupport();
      return {};
    },
  });
};

export default useFeatureSupport;
