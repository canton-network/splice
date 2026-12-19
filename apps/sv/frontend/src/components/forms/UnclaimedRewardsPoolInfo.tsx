// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

import { Alert, Typography } from '@mui/material';
import BigNumber from 'bignumber.js';
import { useAvailableUnclaimedRewardsAmount } from '../../hooks/useAvailableUnclaimedRewardsAmount';

const exceedsPool = (amount: string, poolAmount: BigNumber): boolean => {
  try {
    return new BigNumber(amount).isGreaterThan(poolAmount);
  } catch {
    return false;
  }
};

export const UnclaimedRewardsPoolInfo: React.FC<{ amount: string }> = ({ amount }) => {
  const pool = useAvailableUnclaimedRewardsAmount();
  if (pool.data === undefined) {
    return null;
  }
  return (
    <>
      <Typography data-testid="unclaimed-rewards-pool">
        Unclaimed rewards pool: {pool.data.toFixed()}
      </Typography>
      {exceedsPool(amount, pool.data) && (
        <Alert
          severity="info"
          color="warning"
          variant="outlined"
          data-testid="unclaimed-rewards-pool-warning"
        >
          The entered amount exceeds the unclaimed rewards pool. The vote request will be rejected.
        </Alert>
      )}
    </>
  );
};
