// Copyright © Splice contributors
import { useQuery, UseQueryResult } from '@tanstack/react-query';
import { ListAnsEntriesResponse } from '@canton-network/ans-external-openapi';

import { useExternalAnsClient } from '../../context/AnsServiceContext';

const useEntriesWithPayData = (): UseQueryResult<ListAnsEntriesResponse> => {
  const ansApi = useExternalAnsClient();
  return useQuery({
    queryKey: ['queryEntriesWithPayData'],
    queryFn: async () => {
      return ansApi.listAnsEntries();
    },
  });
};

export default useEntriesWithPayData;
