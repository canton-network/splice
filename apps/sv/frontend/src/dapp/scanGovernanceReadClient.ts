// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import * as openapi from '@canton-network/scan-openapi';
import { DsoRules } from '@daml.js/splice-dso-governance/lib/Splice/DsoRules/module';

import { GovernanceReadClient } from '../contexts/GovernanceReadClientContext';

/**
 * Serves the governance read API from Scan instead of the SV app.
 * Argument-to-request mapping mirrors the operator implementation in `SvAdminServiceContext.tsx`.
 *
 * Vote requests and vote results come from Scan's external `/v1` endpoints and are converted to
 * the SV app's response shapes. Vote results are in the `ledger_api_json` encoding, which the
 * daml.js decoders read as is.
 */
export const scanGovernanceReadClient = (scan: openapi.ScanApi): GovernanceReadClient => ({
  listDsoRulesVoteRequests: async () => {
    const { vote_requests } = await scan.listVoteRequestsV1();
    return { dso_rules_vote_requests: vote_requests };
  },
  // Unlike the SV app, Scan fails these two requests with 503 until it holds all vote results of
  // the network, and includes the bounds of the effective date filters.
  listVoteRequestResults: async (
    limit,
    actionName,
    requester,
    effectiveFrom,
    effectiveTo,
    accepted,
    pageToken
  ) => {
    const { vote_results, next_page_token } = await scan.listVoteResultsV1({
      filters: voteResultsFilters({ actionName, requester, effectiveFrom, effectiveTo, accepted }),
      page_size: limit,
      page_token: pageToken,
    });
    return {
      dso_rules_vote_results: vote_results.map(result => result.vote_result),
      next_page_token,
    };
  },
  countVoteRequestResults: (accepted, effectiveTo) =>
    scan.countVoteResultsV1(voteResultsFilters({ accepted, effectiveTo })),
  lookupDsoRulesVoteRequest: async trackingCid => {
    const { vote_request } = await scan.lookupVoteRequestV1(trackingCid);
    return { dso_rules_vote_request: vote_request };
  },
  // Scan has no batch lookup; the open vote requests are few, so filter the full list.
  listVoteRequestsByTrackingCid: async trackingCids => {
    const { vote_requests } = await scan.listVoteRequestsV1();
    const wanted = new Set(trackingCids);
    return { vote_requests: vote_requests.filter(c => wanted.has(trackingCidOf(c))) };
  },
  getPreviousSvRewardWeight: (svParty, effectiveBefore) =>
    scan.getPreviousSvRewardWeight({ svParty, effectiveBefore }),
  lookupFeaturedAppRightByContractId: contractId =>
    scan.lookupFeaturedAppRightByContractId(contractId),
  listFeaturedAppRightsByProvider: async providerPartyId => {
    const { featured_apps } = await scan.listFeaturedAppRightsByProvider(providerPartyId);
    return { featured_app_rights: featured_apps };
  },
  checkPartyIsHosted: async partyId => {
    const dsoInfo = await scan.getDsoInfoV1();
    const dsoRules = dsoInfo.dso_rules.contract.payload as DsoRules;
    const synchronizerId = dsoRules.config.decentralizedSynchronizer.activeSynchronizerId;
    await scan.getPartyToParticipantV1(synchronizerId, partyId);
  },
  listAmuletPriceVotes: () => scan.listAmuletPriceVotes(),
  // Unlike the SV app, Scan fails this request while the network has no mining rounds at all, so
  // the page then shows an error instead of an empty table.
  listOpenMiningRounds: async () => {
    const { open_mining_rounds } = await scan.getOpenAndIssuingMiningRounds({
      cached_open_mining_round_contract_ids: [],
      cached_issuing_round_contract_ids: [],
    });
    // Nothing is reported as cached, so every entry carries its contract.
    return {
      open_mining_rounds: Object.values(open_mining_rounds).flatMap(round =>
        round.contract ? [round.contract] : []
      ),
    };
  },
  featureSupport: () => scan.featureSupport(),
  // TODO(#8296): add the viewer's SV identity (sv_user, sv_party_id): the SV the wallet user
  // chose from their delegations. Until then there is no viewer and no "you" in the UI.
  getDsoInfo: () => scan.getDsoInfoV1(),
});

const trackingCidOf = (voteRequest: openapi.Contract): string =>
  (voteRequest.payload as { trackingCid?: string | null }).trackingCid ?? voteRequest.contract_id;

const voteResultsFilters = (filters: {
  actionName?: string;
  requester?: string;
  effectiveFrom?: string;
  effectiveTo?: string;
  accepted?: boolean;
}): openapi.VoteResultsFiltersV1 => ({
  action_name: filters.actionName,
  requester: filters.requester,
  effective_from: filters.effectiveFrom === undefined ? undefined : new Date(filters.effectiveFrom),
  effective_to: filters.effectiveTo === undefined ? undefined : new Date(filters.effectiveTo),
  accepted: filters.accepted,
});
