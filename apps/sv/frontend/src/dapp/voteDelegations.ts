// Copyright © Splice contributors
import { DsoRules } from '@daml.js/splice-dso-governance/lib/Splice/DsoRules/module';
import { VoteDelegation } from '@daml.js/splice-dso-governance/lib/Splice/DsoRules/VoteDelegation/module';
import { ContractId } from '@daml/types';
import { z } from 'zod';

import {
  Cip103Provider,
  DEFAULT_WALLET_TIMEOUT_MS,
  ledgerApi,
  toWalletRequestError,
  WalletRequestError,
} from './cip103';

/** An active `VoteDelegation` contract, as the voter party's validator reports it. */
export interface VoteDelegationContract {
  contractId: ContractId<VoteDelegation>;
  /** The template id with the package id, which says which package version created the contract. */
  templateId: string;
  payload: VoteDelegation;
  createdAt: string;
  /** The synchronizer the contract is assigned to. */
  synchronizerId: string;
}

export interface FindVoteDelegationsOptions {
  /**
   * The most contracts to ask for in one request. Must not exceed the validator's
   * `http-list-max-elements-limit` (200 by default).
   */
  pageSize?: number;
  /** How long to wait for the wallet's answer to each request. */
  timeoutMs?: number;
}

const DEFAULT_PAGE_SIZE = 100;
// Bounds the requests of one search, in case a wallet keeps returning full pages.
const MAX_PAGES = 100;

// The filter names the template by its package name; the ledger reports it with the package id.
const VOTE_DELEGATION_PACKAGE_NAME = 'splice-dso-governance';
const VOTE_DELEGATION_QUALIFIED_NAME = 'Splice.DsoRules.VoteDelegation:VoteDelegation';

// The ledger rejects a filter for a template it does not know: no version of the package is on
// the validator, or none defines the template. The party then holds no such contracts.
const UNKNOWN_TEMPLATE_ERRORS = new Set([
  'PACKAGE_NAMES_NOT_FOUND',
  'NO_TEMPLATES_FOR_PACKAGE_NAME_AND_QUALIFIED_NAME',
  'TEMPLATES_OR_INTERFACES_NOT_FOUND',
]);

const ledgerEndResponse = z.object({
  // Left out when the ledger is empty.
  offset: z.number().int().nonnegative().optional(),
});

const activeContractsResponse = z.array(
  z.object({
    // Holds one of `JsActiveContract`, `JsEmpty`, `JsIncompleteAssigned` and
    // `JsIncompleteUnassigned`; only an active contract counts.
    contractEntry: z
      .object({
        JsActiveContract: z
          .object({
            createdEvent: z.object({
              contractId: z.string(),
              templateId: z.string(),
              packageName: z.string(),
              createdAt: z.string(),
              createArgument: z.unknown(),
            }),
            synchronizerId: z.string(),
          })
          .optional(),
      })
      .optional(),
    streamContinuationToken: z.string().optional(),
  })
);

type ActiveContractsResponse = z.infer<typeof activeContractsResponse>;

// Every contract on a page can have problems; the first ones say what is wrong with the answer.
const MAX_REPORTED_ISSUES = 3;

const parseResponse = <T>(schema: z.ZodType<T>, response: unknown, request: string): T => {
  const result = schema.safeParse(response);
  if (!result.success) {
    const firstIssues = new z.ZodError(result.error.issues.slice(0, MAX_REPORTED_ISSUES));
    throw new WalletRequestError(
      'invalidResponse',
      `${request} failed: unexpected answer: ${z.prettifyError(firstIssues)}`
    );
  }
  return result.data;
};

const getLedgerEnd = async (provider: Cip103Provider, timeoutMs: number): Promise<number> => {
  const response = await ledgerApi(
    provider,
    { requestMethod: 'get', resource: '/v2/state/ledger-end' },
    timeoutMs
  );
  return parseResponse(ledgerEndResponse, response, 'GET /v2/state/ledger-end').offset ?? 0;
};

const getActiveVoteDelegations = async (
  provider: Cip103Provider,
  request: {
    voterParty: string;
    offset: number;
    pageSize: number;
    continuationToken: string | undefined;
    timeoutMs: number;
  }
): Promise<ActiveContractsResponse> => {
  const { voterParty, offset, pageSize, continuationToken, timeoutMs } = request;
  const response = await ledgerApi(
    provider,
    {
      requestMethod: 'post',
      resource: '/v2/state/active-contracts',
      query: { limit: String(pageSize) },
      body: {
        activeAtOffset: offset,
        eventFormat: {
          filtersByParty: {
            [voterParty]: {
              cumulative: [
                {
                  identifierFilter: {
                    TemplateFilter: {
                      value: {
                        templateId: VoteDelegation.templateId,
                        includeCreatedEventBlob: false,
                      },
                    },
                  },
                },
              ],
            },
          },
          verbose: false,
        },
        ...(continuationToken === undefined ? {} : { streamContinuationToken: continuationToken }),
      },
    },
    timeoutMs
  );
  return parseResponse(activeContractsResponse, response, 'POST /v2/state/active-contracts');
};

const toVoteDelegationContract = (
  element: ActiveContractsResponse[number]
): VoteDelegationContract | undefined => {
  const activeContract = element.contractEntry?.JsActiveContract;
  if (activeContract === undefined) {
    return undefined;
  }
  const { createdEvent, synchronizerId } = activeContract;
  if (
    createdEvent.packageName !== VOTE_DELEGATION_PACKAGE_NAME ||
    !createdEvent.templateId.endsWith(`:${VOTE_DELEGATION_QUALIFIED_NAME}`)
  ) {
    return undefined;
  }
  const payload = VoteDelegation.decoder.run(createdEvent.createArgument);
  if (!payload.ok) {
    throw new WalletRequestError(
      'invalidResponse',
      `POST /v2/state/active-contracts failed: VoteDelegation ${createdEvent.contractId} has an unexpected payload: ${payload.error.message}`
    );
  }
  return {
    contractId: createdEvent.contractId as ContractId<VoteDelegation>,
    templateId: createdEvent.templateId,
    payload: payload.result,
    createdAt: createdEvent.createdAt,
    synchronizerId,
  };
};

/**
 * Finds the active `VoteDelegation` contracts of the voter party: the delegations it holds from SVs.
 *
 * Reads them through the wallet's `ledgerApi` method from the voter party's validator, as the voter
 * party, at the ledger end. Keeps only the contracts whose `voterParty` is the given party: the
 * filter by party also returns the delegations the party granted as an SV, and a wallet may ignore
 * the filter. If the validator does not know the template, the party holds no delegations.
 *
 * Fails with a `WalletRequestError` if the wallet or the ledger fails; it never reports a failure
 * as an empty list.
 */
export const findVoteDelegations = async (
  provider: Cip103Provider,
  voterParty: string,
  options: FindVoteDelegationsOptions = {}
): Promise<VoteDelegationContract[]> => {
  const { pageSize = DEFAULT_PAGE_SIZE, timeoutMs = DEFAULT_WALLET_TIMEOUT_MS } = options;
  try {
    const offset = await getLedgerEnd(provider, timeoutMs);
    if (offset === 0) {
      return [];
    }
    const delegations = new Map<string, VoteDelegationContract>();
    let continuationToken: string | undefined;
    for (let page = 1; ; page++) {
      const elements = await getActiveVoteDelegations(provider, {
        voterParty,
        offset,
        pageSize,
        continuationToken,
        timeoutMs,
      });
      for (const element of elements) {
        const contract = toVoteDelegationContract(element);
        if (contract?.payload.voterParty === voterParty) {
          delegations.set(contract.contractId, contract);
        }
      }
      if (elements.length < pageSize) {
        return [...delegations.values()];
      }
      // A full page: continue after its last contract.
      const nextToken = elements[elements.length - 1].streamContinuationToken;
      if (!nextToken || nextToken === continuationToken || page >= MAX_PAGES) {
        throw new WalletRequestError(
          'invalidResponse',
          `POST /v2/state/active-contracts failed: cannot read past page ${page} of the active contracts`
        );
      }
      continuationToken = nextToken;
    }
  } catch (error) {
    const walletError = toWalletRequestError(error);
    if (
      walletError.kind === 'ledger' &&
      walletError.cantonErrorCode !== undefined &&
      UNKNOWN_TEMPLATE_ERRORS.has(walletError.cantonErrorCode)
    ) {
      return [];
    }
    throw walletError;
  }
};

/**
 * Whether the SV that granted a delegation is an SV now, according to the current `DsoRules`:
 * - `active`: it is an SV; only its delegations can be used to vote.
 * - `offboarded`: it was offboarded, which can leave its delegations behind.
 * - `unknown`: it is neither an SV nor listed as offboarded, such as a party that never was an SV:
 *   any party can create a `VoteDelegation` that names a voter party.
 */
export type DelegatingSvStatus = 'active' | 'offboarded' | 'unknown';

/** An SV the voter party holds one or more delegations from. */
export interface DelegatingSv {
  /** The SV's party, the signatory of its delegations. */
  sv: string;
  /** The SV's name in the `DsoRules`, unless the status is `unknown`. */
  svName: string | undefined;
  status: DelegatingSvStatus;
  /** The delegation to vote with: the most recently created one. */
  delegation: VoteDelegationContract;
  /**
   * All of the SV's delegations to the voter party, most recent first. `VoteDelegation` has no
   * key, so an SV can have more than one, each usable to vote.
   */
  delegations: VoteDelegationContract[];
}

const STATUS_ORDER: Record<DelegatingSvStatus, number> = { active: 0, offboarded: 1, unknown: 2 };

const compareStrings = (a: string, b: string): number => (a < b ? -1 : a > b ? 1 : 0);

const mostRecentFirst = (a: VoteDelegationContract, b: VoteDelegationContract): number =>
  Date.parse(b.createdAt) - Date.parse(a.createdAt) || compareStrings(a.contractId, b.contractId);

/**
 * Groups the voter party's delegations by the SV that granted them, and tells from the current
 * `DsoRules` whether each SV is still an SV. Leaves out delegations for another DSO. Sorted with
 * the active SVs first, then by name.
 */
export const toDelegatingSvs = (
  delegations: readonly VoteDelegationContract[],
  dsoRules: Pick<DsoRules, 'dso' | 'svs' | 'offboardedSvs'>
): DelegatingSv[] => {
  const bySv = new Map<string, VoteDelegationContract[]>();
  for (const delegation of delegations) {
    if (delegation.payload.dso === dsoRules.dso) {
      const sv = delegation.payload.sv;
      bySv.set(sv, [...(bySv.get(sv) ?? []), delegation]);
    }
  }
  return [...bySv.entries()]
    .map(([sv, svDelegations]): DelegatingSv => {
      const sorted = svDelegations.toSorted(mostRecentFirst);
      const svInfo = dsoRules.svs.get(sv);
      const offboardedSvInfo = dsoRules.offboardedSvs.get(sv);
      return {
        sv,
        svName: svInfo?.name ?? offboardedSvInfo?.name,
        status: svInfo ? 'active' : offboardedSvInfo ? 'offboarded' : 'unknown',
        delegation: sorted[0],
        delegations: sorted,
      };
    })
    .toSorted(
      (a, b) =>
        STATUS_ORDER[a.status] - STATUS_ORDER[b.status] ||
        (a.svName ?? '').localeCompare(b.svName ?? '') ||
        compareStrings(a.sv, b.sv)
    );
};
