// Copyright © Splice contributors
import { useUserState } from '@canton-network/splice-common-frontend';
import { useQuery, UseQueryResult } from '@tanstack/react-query';

import { useWalletClient, UserStatusResponse } from '../../context/WalletServiceContext';

export const useUserStatus = (): UseQueryResult<UserStatusResponse> => {
  const { userStatus } = useWalletClient();
  const { isAuthenticated } = useUserState();

  return useQuery({
    queryKey: ['user-status', isAuthenticated],
    queryFn: userStatus,
    enabled: !!isAuthenticated,
  });
};
