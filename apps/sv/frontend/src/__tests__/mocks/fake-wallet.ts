// Copyright © Splice contributors
import { dsoInfo } from '@canton-network/splice-common-test-handlers';
import { packageId } from '@daml.js/splice-dso-governance';

import { Cip103Provider, Cip103Request } from '../../dapp/cip103';

export const voteDelegationTemplateId = `${packageId}:Splice.DsoRules.VoteDelegation:VoteDelegation`;
export const synchronizerId =
  'global-domain::122055a47664fedb096eae187994dfbf8d2321a1778b43bac567206d3ebbe9eb09b9';
export const defaultCreatedAt = '2026-12-01T10:00:00.123456Z';

/** A `VoteDelegation` contract on the fake ledger. */
export interface FakeVoteDelegation {
  contractId: string;
  sv: string;
  voterParty: string;
  dso?: string;
  createdAt?: string;
}

/** An element of the JSON Ledger API's answer to `POST /v2/state/active-contracts`. */
export const activeContractElement = (
  delegation: FakeVoteDelegation,
  streamContinuationToken?: string
): {
  workflowId: string;
  contractEntry: {
    JsActiveContract: {
      createdEvent: Record<string, unknown>;
      synchronizerId: string;
      reassignmentCounter: number;
    };
  };
  streamContinuationToken?: string;
} => ({
  workflowId: '',
  contractEntry: {
    JsActiveContract: {
      createdEvent: {
        offset: 17,
        nodeId: 0,
        contractId: delegation.contractId,
        templateId: voteDelegationTemplateId,
        contractKey: null,
        createArgument: {
          dso: delegation.dso ?? dsoInfo.dso_party_id,
          sv: delegation.sv,
          voterParty: delegation.voterParty,
        },
        createdEventBlob: '',
        interfaceViews: [],
        witnessParties: [delegation.voterParty],
        signatories: [delegation.sv],
        observers: [delegation.voterParty],
        createdAt: delegation.createdAt ?? defaultCreatedAt,
        packageName: 'splice-dso-governance',
        representativePackageId: packageId,
        acsDelta: true,
      },
      synchronizerId,
      reassignmentCounter: 0,
    },
  },
  ...(streamContinuationToken === undefined ? {} : { streamContinuationToken }),
});

/** An error the way a CIP-103 wallet reports one: a JSON-RPC error code, and maybe data. */
export const walletError = (code: number, message: string, data?: unknown): Error =>
  Object.assign(new Error(message), { code, data });

interface ActiveContractsRequestBody {
  activeAtOffset: number;
  eventFormat: { filtersByParty: Record<string, unknown> };
  streamContinuationToken?: string;
}

/**
 * A CIP-103 wallet whose `ledgerApi` method serves the active `VoteDelegation` contracts of a fake
 * ledger the way the JSON Ledger API does: the contracts a party in the filter is a stakeholder of,
 * at most `limit` at a time, each with a continuation token. Records the requests it gets.
 */
export const fakeWallet = (
  delegations: FakeVoteDelegation[],
  options: {
    ledgerEnd?: number;
    // Also return contracts the requesting party is not a stakeholder of, like a broken wallet.
    ignorePartyFilter?: boolean;
    activeContractsError?: unknown;
  } = {}
): { provider: Cip103Provider; requests: Cip103Request[] } => {
  const { ledgerEnd = 42, ignorePartyFilter = false, activeContractsError } = options;
  const requests: Cip103Request[] = [];
  const provider: Cip103Provider = {
    request: async args => {
      requests.push(args);
      const { requestMethod, resource, query, body } = args.params;
      if (requestMethod === 'get' && resource === '/v2/state/ledger-end') {
        // The JSON Ledger API leaves out a zero offset.
        return ledgerEnd === 0 ? {} : { offset: ledgerEnd };
      }
      if (requestMethod === 'post' && resource === '/v2/state/active-contracts') {
        if (activeContractsError !== undefined) {
          throw activeContractsError;
        }
        const { eventFormat, streamContinuationToken } =
          body as unknown as ActiveContractsRequestBody;
        const parties = Object.keys(eventFormat.filtersByParty);
        const visible = delegations.filter(
          d => ignorePartyFilter || parties.includes(d.sv) || parties.includes(d.voterParty)
        );
        const start =
          streamContinuationToken === undefined
            ? 0
            : Number(streamContinuationToken.replace('token-', '')) + 1;
        const end = query?.limit === undefined ? visible.length : start + Number(query.limit);
        return visible
          .slice(start, end)
          .map((d, i) => activeContractElement(d, `token-${start + i}`));
      }
      throw walletError(-32601, `Unexpected request: ${requestMethod} ${resource}`);
    },
  };
  return { provider, requests };
};
