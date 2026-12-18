// Copyright © Splice contributors
import { useQuery, UseQueryResult } from '@tanstack/react-query';
import { NodeStatus } from '@canton-network/sv-openapi';

import { useSvAdminClient } from '../contexts/SvAdminServiceContext';

export const useMediatorStatus = (): UseQueryResult<NodeStatus> => {
  const { getMediatorNodeStatus } = useSvAdminClient();
  return useQuery({
    queryKey: ['getMediatorNodeStatus'],
    queryFn: async () => await getMediatorNodeStatus(),
    refetchInterval: 10_000,
  });
};
