// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

import { retryOnRateLimit } from '@canton-network/splice-common-frontend';
import { useQuery, UseQueryResult } from '@tanstack/react-query';
import BigNumber from 'bignumber.js';
import { useOptionalSvAdminClient } from '../contexts/SvAdminServiceContext';

export const useAvailableUnclaimedRewardsAmount = (): UseQueryResult<BigNumber> => {
  const svAdminClient = useOptionalSvAdminClient();
  return useQuery({
    queryKey: ['getAvailableUnclaimedRewardsAmount', !!svAdminClient],
    queryFn: async () => {
      const { amount } = await svAdminClient!.getAvailableUnclaimedRewardsAmount();
      return new BigNumber(amount);
    },
    enabled: !!svAdminClient,
    refetchInterval: 10 * 60 * 1000,
    retry: retryOnRateLimit,
  });
};
