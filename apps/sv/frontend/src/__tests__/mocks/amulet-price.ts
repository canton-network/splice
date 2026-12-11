// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import { dsoInfo } from '@canton-network/splice-common-test-handlers';
import {
  Contract,
  GetOpenAndIssuingMiningRoundsResponse,
  ListAmuletPriceVotesResponse,
} from '@canton-network/scan-openapi';

import { svPartyId } from './constants';

const amuletPriceVote = (sv: string, amuletPrice: string, index: number): Contract => ({
  template_id:
    '2790a114f83d5f290261fae1e7e46fba75a861a3dd603c6b4ef6b67b49053948:Splice.DSO.AmuletPrice:AmuletPriceVote',
  contract_id: `00amuletpricevote${index}`,
  payload: {
    dso: dsoInfo.dso_party_id,
    sv,
    amuletPrice,
    lastUpdatedAt: '2024-08-05T16:20:50.974657Z',
  },
  created_event_blob: '',
  created_at: '2024-08-05T16:20:50.974657Z',
});

export const otherSvPartyId =
  'Digital-Asset-Eng-2::1220ed548efbcc22bb5097bd5a98303d1d64ab519f9568cdc1676ef1630da1fa6832';

// Desired prices 1.5 and 0.5: the median is 1.0.
export const amuletPriceVotes: ListAmuletPriceVotesResponse = {
  amulet_price_votes: [
    amuletPriceVote(svPartyId, '1.5', 1),
    amuletPriceVote(otherSvPartyId, '0.5', 2),
  ],
};

const openMiningRound = (round: string): Contract => ({
  template_id:
    'a36ef8888fb44caae13d96341ce1fabd84fc9e2e7b209bbc3caabb48b6be1668:Splice.Round:OpenMiningRound',
  contract_id: `00openmininground${round}`,
  payload: {
    dso: dsoInfo.dso_party_id,
    tickDuration: { microseconds: '600000000' },
    issuingFor: { microseconds: '10200000000' },
    amuletPrice: '0.005',
    issuanceConfig: {
      validatorRewardPercentage: '0.05',
      unfeaturedAppRewardCap: '0.6',
      appRewardPercentage: '0.15',
      featuredAppRewardCap: '100.0',
      amuletToIssuePerYear: '40000000000.0',
      validatorRewardCap: '0.2',
      optValidatorFaucetCap: '2.85',
      optDevelopmentFundPercentage: '0.05',
    },
    opensAt: '2024-08-05T16:30:50.974657Z',
    transferConfigUsd: {
      holdingFee: { rate: '0.0000190259' },
      extraFeaturedAppRewardAmount: '1.0',
      maxNumInputs: '100',
      lockHolderFee: { fee: '0.005' },
      createFee: { fee: '0.03' },
      maxNumLockHolders: '50',
      transferFee: { initialRate: '0.01', steps: [{ _1: '100.0', _2: '0.001' }] },
      maxNumOutputs: '100',
      tokenStandardMaxTTL: null,
    },
    targetClosesAt: '2024-08-05T16:50:50.974657Z',
    round: { number: round },
  },
  created_event_blob: '',
  created_at: '2024-08-05T16:20:50.974657Z',
});

export const openAndIssuingMiningRounds: GetOpenAndIssuingMiningRoundsResponse = {
  time_to_live_in_microseconds: 600000000,
  open_mining_rounds: Object.fromEntries(
    ['17', '18'].map(round => {
      const contract = openMiningRound(round);
      return [contract.contract_id, { contract, domain_id: 'global-domain::1220' }];
    })
  ),
  issuing_mining_rounds: {},
};
