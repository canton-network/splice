// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import { useSvClient } from '@canton-network/splice-common-frontend';
import { GetDsoInfoResponse, ListDsoRulesVoteResultsResponse } from '@canton-network/sv-openapi';
import React, { useContext, useMemo } from 'react';

import { SvAdminClient, useSvAdminClient } from './SvAdminServiceContext';

/**
 * The read-only subset of the SV app API that the governance pages need.
 * Operator mode serves it from the SV app; other modes can serve it from elsewhere.
 */
export type GovernanceReadClient = Pick<
  SvAdminClient,
  | 'listDsoRulesVoteRequests'
  | 'countVoteRequestResults'
  | 'listVoteRequestsByTrackingCid'
  | 'getPreviousSvRewardWeight'
  | 'lookupFeaturedAppRightByContractId'
  | 'listFeaturedAppRightsByProvider'
  | 'listAmuletPriceVotes'
  | 'listOpenMiningRounds'
  | 'featureSupport'
> & {
  listVoteRequestResults: (
    limit: number,
    actionName?: string,
    requester?: string,
    effectiveFrom?: string,
    effectiveTo?: string,
    accepted?: boolean,
    pageToken?: VoteResultsPageToken
  ) => Promise<GovernanceVoteResultsResponse>;
  // Looks up an open vote request by its tracking id: the `trackingCid` in its payload or,
  // if that is not set, its contract id.
  lookupDsoRulesVoteRequest: SvAdminClient['lookupDsoRulesVoteRequest'];
  getDsoInfo: () => Promise<GovernanceDsoInfoResponse>;
  // Rejects if no participant hosts the party.
  checkPartyIsHosted: (partyId: string) => Promise<void>;
};

/** Opaque cursor of a page of vote results; only valid for the client that returned it. */
export type VoteResultsPageToken = string;

export type GovernanceVoteResultsResponse = Omit<
  ListDsoRulesVoteResultsResponse,
  'next_page_token'
> & { next_page_token?: VoteResultsPageToken };

export type GovernanceDsoInfoResponse = Omit<GetDsoInfoResponse, 'sv_user' | 'sv_party_id'> &
  Partial<Pick<GetDsoInfoResponse, 'sv_user' | 'sv_party_id'>>;

const GovernanceReadClientContext = React.createContext<GovernanceReadClient | undefined>(
  undefined
);

export const GovernanceReadClientProvider: React.FC<
  React.PropsWithChildren<{ client: GovernanceReadClient }>
> = ({ client, children }) => (
  <GovernanceReadClientContext.Provider value={client}>
    {children}
  </GovernanceReadClientContext.Provider>
);

export const useGovernanceReadClient: () => GovernanceReadClient = () => {
  const client = useContext<GovernanceReadClient | undefined>(GovernanceReadClientContext);
  if (!client) {
    throw new Error('Governance read client not initialized');
  }
  return client;
};

export const SvAppGovernanceReadClientProvider: React.FC<React.PropsWithChildren> = ({
  children,
}) => {
  const svAdminClient = useSvAdminClient();
  const svClient = useSvClient();

  const client: GovernanceReadClient = useMemo(
    () => ({
      listDsoRulesVoteRequests: svAdminClient.listDsoRulesVoteRequests,
      // The SV app's page token is a number.
      listVoteRequestResults: async (
        limit,
        actionName,
        requester,
        effectiveFrom,
        effectiveTo,
        accepted,
        pageToken
      ) => {
        const { next_page_token, ...response } = await svAdminClient.listVoteRequestResults(
          limit,
          actionName,
          requester,
          effectiveFrom,
          effectiveTo,
          accepted,
          pageToken === undefined ? undefined : Number(pageToken)
        );
        return { ...response, next_page_token: next_page_token?.toString() };
      },
      countVoteRequestResults: svAdminClient.countVoteRequestResults,
      lookupDsoRulesVoteRequest: svAdminClient.lookupDsoRulesVoteRequest,
      listVoteRequestsByTrackingCid: svAdminClient.listVoteRequestsByTrackingCid,
      getPreviousSvRewardWeight: svAdminClient.getPreviousSvRewardWeight,
      lookupFeaturedAppRightByContractId: svAdminClient.lookupFeaturedAppRightByContractId,
      listFeaturedAppRightsByProvider: svAdminClient.listFeaturedAppRightsByProvider,
      checkPartyIsHosted: async partyId => {
        await svAdminClient.getPartyToParticipant(partyId);
      },
      listAmuletPriceVotes: svAdminClient.listAmuletPriceVotes,
      listOpenMiningRounds: svAdminClient.listOpenMiningRounds,
      featureSupport: svAdminClient.featureSupport,
      getDsoInfo: svClient.getDsoInfo,
    }),
    [svAdminClient, svClient]
  );

  return <GovernanceReadClientProvider client={client}>{children}</GovernanceReadClientProvider>;
};
