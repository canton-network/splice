// Copyright © Splice contributors
import { SvInfo } from '@canton-network/splice-common-frontend';
import { useScanClient } from '@canton-network/splice-common-frontend/scan-api';
import { useQuery, UseQueryResult } from '@tanstack/react-query';

export const useSvInfo = (): UseQueryResult<SvInfo> => {
  const scanClient = useScanClient();
  return useQuery({
    queryKey: ['getSvInfo'],
    queryFn: async () => {
      const resp = await scanClient.getSvInfo();
      return {
        svUser: resp.sv_user,
        svPartyId: resp.sv_party_id,
      };
    },
  });
};
