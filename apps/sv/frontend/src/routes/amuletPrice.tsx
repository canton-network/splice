// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import * as React from 'react';

import { Box } from '@mui/material';

import DesiredAmuletPrice from '../components/amuletprice/DesiredAmuletPrice';
import OpenMiningRounds from '../components/amuletprice/OpenMiningRounds';
import { MedianAmuletPrice } from '../components/amuletprice/MedianAmuletPrice';
import { useDappModeConfig, useSvConfig } from '../utils';

const AmuletPrice: React.FC = () => {
  const config = useSvConfig();
  // Desired prices are set by the node operator through the SV app; dApp mode only shows them.
  const canEditVote = useDappModeConfig() === undefined;

  return (
    <Box sx={{ p: 4 }}>
      <MedianAmuletPrice amuletName={config.spliceInstanceNames.amuletName} />
      <DesiredAmuletPrice canEditVote={canEditVote} />
      <OpenMiningRounds />
    </Box>
  );
};

export default AmuletPrice;
