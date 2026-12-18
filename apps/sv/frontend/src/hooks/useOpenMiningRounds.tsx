// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import { Contract } from '@canton-network/splice-common-frontend-utils';
import { useQuery, UseQueryResult } from '@tanstack/react-query';

import { OpenMiningRound } from '@daml.js/splice-amulet/lib/Splice/Round';

import { useGovernanceReadClient } from '../contexts/GovernanceReadClientContext';

export const useOpenMiningRounds = (): UseQueryResult<Contract<OpenMiningRound>[]> => {
  const { listOpenMiningRounds } = useGovernanceReadClient();
  return useQuery({
    queryKey: ['listOpenMiningRounds'],
    queryFn: async () => {
      const { open_mining_rounds } = await listOpenMiningRounds();
      return open_mining_rounds.map(r => Contract.decodeOpenAPI(r, OpenMiningRound));
    },
  });
};
