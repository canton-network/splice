// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import * as openapi from '@canton-network/scan-openapi';
import { DsoRules } from '@daml.js/splice-dso-governance/lib/Splice/DsoRules/module';

import { GovernanceReadClient } from '../contexts/GovernanceReadClientContext';

/**
 * Serves the governance read API from Scan instead of the SV app.
 * Argument-to-request mapping mirrors the operator implementation in `SvAdminServiceContext.tsx`.
 */
export const scanGovernanceReadClient = (scan: openapi.ScanApi): GovernanceReadClient => ({
  listDsoRulesVoteRequests: () => scan.listDsoRulesVoteRequests(),
  listVoteRequestResults: (
    limit,
    actionName,
    requester,
    effectiveFrom,
    effectiveTo,
    accepted,
    pageToken
  ) =>
    scan.listVoteRequestResults({
      actionName,
      accepted,
      requester,
      effectiveFrom,
      effectiveTo,
      limit,
      pageToken,
    }),
  countVoteRequestResults: (accepted, effectiveTo) =>
    scan.countVoteRequestResults({ accepted, effectiveTo }),
  lookupDsoRulesVoteRequest: voteRequestContractId =>
    scan.lookupDsoRulesVoteRequest(voteRequestContractId),
  listVoteRequestsByTrackingCid: voteRequestContractIds =>
    scan.listVoteRequestsByTrackingCid({ vote_request_contract_ids: voteRequestContractIds }),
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
