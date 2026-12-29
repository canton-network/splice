// Copyright © Splice contributors
import { dsoInfo } from '@canton-network/splice-common-test-handlers';
import { DsoRules } from '@daml.js/splice-dso-governance/lib/Splice/DsoRules/module';
import { VoteDelegation } from '@daml.js/splice-dso-governance/lib/Splice/DsoRules/VoteDelegation/module';
import { ContractId } from '@daml/types';
import { describe, expect, test } from 'vitest';

import { Cip103Provider, WalletRequestError } from '../../dapp/cip103';
import {
  findVoteDelegations,
  toDelegatingSvs,
  VoteDelegationContract,
} from '../../dapp/voteDelegations';
import {
  activeContractElement,
  defaultCreatedAt,
  fakeWallet,
  synchronizerId,
  voteDelegationTemplateId,
  walletError,
} from '../mocks/fake-wallet';

const dso = dsoInfo.dso_party_id;
const dsoRules = DsoRules.decoder.runWithException(dsoInfo.dso_rules.contract.payload);
const [[svA, { name: svAName }], [svB, { name: svBName }]] = dsoRules.svs.entriesArray();
const voter = 'voter::12204f1c4d4a9d2a0cfe1f0bb1a3e8c2b7a4fd1d9c6c2f73b5a8e6d0b1c9e7f2a3b4';
const otherVoter =
  'other-voter::1220a7b8c9d0e1f2a3b4c5d6e7f8091a2b3c4d5e6f708192a3b4c5d6e7f8091a2b';

// Answers the ledger end and the active contracts with the given JSON.
const walletAnswering = (ledgerEnd: unknown, activeContracts: unknown): Cip103Provider => ({
  request: async ({ params }) =>
    params.resource === '/v2/state/ledger-end' ? ledgerEnd : activeContracts,
});

describe('findVoteDelegations', () => {
  test('finds the delegations the voter party holds', async () => {
    const { provider } = fakeWallet([
      { contractId: 'cid-a', sv: svA, voterParty: voter },
      { contractId: 'cid-b', sv: svB, voterParty: voter, createdAt: '2026-12-02T08:00:00Z' },
    ]);

    expect(await findVoteDelegations(provider, voter)).toEqual([
      {
        contractId: 'cid-a',
        templateId: voteDelegationTemplateId,
        payload: { dso, sv: svA, voterParty: voter },
        createdAt: defaultCreatedAt,
        synchronizerId,
      },
      {
        contractId: 'cid-b',
        templateId: voteDelegationTemplateId,
        payload: { dso, sv: svB, voterParty: voter },
        createdAt: '2026-12-02T08:00:00Z',
        synchronizerId,
      },
    ]);
  });

  test("reads the voter party's VoteDelegation contracts at the ledger end", async () => {
    const { provider, requests } = fakeWallet([]);

    await findVoteDelegations(provider, voter);

    // No query string in `resource` and no `headers`: the Wallet Gateway rejects both.
    expect(requests).toEqual([
      { method: 'ledgerApi', params: { requestMethod: 'get', resource: '/v2/state/ledger-end' } },
      {
        method: 'ledgerApi',
        params: {
          requestMethod: 'post',
          resource: '/v2/state/active-contracts',
          query: { limit: '100' },
          body: {
            activeAtOffset: 42,
            eventFormat: {
              filtersByParty: {
                [voter]: {
                  cumulative: [
                    {
                      identifierFilter: {
                        TemplateFilter: {
                          value: {
                            templateId:
                              '#splice-dso-governance:Splice.DsoRules.VoteDelegation:VoteDelegation',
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
          },
        },
      },
    ]);
  });

  test('finds no delegations if the voter party holds none', async () => {
    const { provider, requests } = fakeWallet([
      { contractId: 'cid-other', sv: svA, voterParty: otherVoter },
    ]);

    expect(await findVoteDelegations(provider, voter)).toEqual([]);
    expect(requests).toHaveLength(2);
  });

  test('finds no delegations on an empty ledger', async () => {
    const { provider, requests } = fakeWallet([], { ledgerEnd: 0 });

    expect(await findVoteDelegations(provider, voter)).toEqual([]);
    expect(requests.map(r => r.params.resource)).toEqual(['/v2/state/ledger-end']);
  });

  test('keeps only the delegations to the voter party', async () => {
    const { provider } = fakeWallet(
      [
        { contractId: 'cid-to-voter', sv: svA, voterParty: voter },
        // The voter party is also an SV here, and signs a delegation to another voter party.
        { contractId: 'cid-from-voter', sv: voter, voterParty: otherVoter },
        // Not the voter party's contract at all; a wallet that ignores the filter returns it.
        { contractId: 'cid-unrelated', sv: svB, voterParty: otherVoter },
      ],
      { ignorePartyFilter: true }
    );

    const found = await findVoteDelegations(provider, voter);

    expect(found.map(d => d.contractId)).toEqual(['cid-to-voter']);
  });

  test('returns every delegation of an SV that delegated more than once', async () => {
    const { provider } = fakeWallet([
      { contractId: 'cid-a-1', sv: svA, voterParty: voter },
      { contractId: 'cid-a-2', sv: svA, voterParty: voter },
      { contractId: 'cid-b', sv: svB, voterParty: voter },
    ]);

    const found = await findVoteDelegations(provider, voter);

    expect(found.map(d => d.contractId)).toEqual(['cid-a-1', 'cid-a-2', 'cid-b']);
  });

  test('reads a result that comes in several pieces', async () => {
    const delegations = [1, 2, 3, 4, 5].map(i => ({
      contractId: `cid-${i}`,
      sv: i % 2 ? svA : svB,
      voterParty: voter,
    }));
    const { provider, requests } = fakeWallet(delegations);

    const found = await findVoteDelegations(provider, voter, { pageSize: 2 });

    expect(found.map(d => d.contractId)).toEqual(['cid-1', 'cid-2', 'cid-3', 'cid-4', 'cid-5']);
    const pages = requests.slice(1).map(r => r.params);
    expect(pages.map(p => p.query)).toEqual([{ limit: '2' }, { limit: '2' }, { limit: '2' }]);
    expect(pages.map(p => p.body?.activeAtOffset)).toEqual([42, 42, 42]);
    expect(pages.map(p => p.body?.streamContinuationToken)).toEqual([
      undefined,
      'token-1',
      'token-3',
    ]);
  });

  test('gives up on a list that does not end within 100 full pages', async () => {
    const delegations = Array.from({ length: 101 }, (_, i) => ({
      contractId: `cid-${i}`,
      sv: svA,
      voterParty: voter,
    }));
    const { provider, requests } = fakeWallet(delegations);

    await expect(findVoteDelegations(provider, voter, { pageSize: 1 })).rejects.toMatchObject({
      kind: 'invalidResponse',
    });
    // The ledger end and 100 pages.
    expect(requests).toHaveLength(101);
  });

  test('skips entries that are not active VoteDelegation contracts', async () => {
    const otherTemplate = activeContractElement({
      contractId: 'cid-x',
      sv: svA,
      voterParty: voter,
    });
    otherTemplate.contractEntry.JsActiveContract.createdEvent.templateId = `${voteDelegationTemplateId}Proposal`;
    const otherPackage = activeContractElement({ contractId: 'cid-y', sv: svA, voterParty: voter });
    otherPackage.contractEntry.JsActiveContract.createdEvent.packageName = 'other-governance';
    const provider = walletAnswering({ offset: 42 }, [
      { contractEntry: { JsEmpty: {} } },
      { contractEntry: { JsIncompleteUnassigned: { unassignedEvent: {} } } },
      otherTemplate,
      otherPackage,
      activeContractElement({ contractId: 'cid-a', sv: svA, voterParty: voter }),
    ]);

    const found = await findVoteDelegations(provider, voter);

    expect(found.map(d => d.contractId)).toEqual(['cid-a']);
  });

  test('finds a delegation created with a later version of the package', async () => {
    const element = activeContractElement({ contractId: 'cid-a', sv: svA, voterParty: voter });
    const { createdEvent } = element.contractEntry.JsActiveContract;
    createdEvent.templateId = `${'0'.repeat(64)}:Splice.DsoRules.VoteDelegation:VoteDelegation`;
    // A later version can add optional fields.
    createdEvent.createArgument = { dso, sv: svA, voterParty: voter, addedField: 'new' };
    const provider = walletAnswering({ offset: 42 }, [element]);

    const found = await findVoteDelegations(provider, voter);

    expect(found).toMatchObject([
      { templateId: createdEvent.templateId, payload: { dso, sv: svA, voterParty: voter } },
    ]);
  });

  test.each([
    {
      description: 'no version of the package (as the Wallet Gateway reports it)',
      error: walletError(
        -32603,
        'The following package names do not match upgradable packages uploaded on this participant: [splice-dso-governance] (NOT_FOUND)',
        {
          code: 'PACKAGE_NAMES_NOT_FOUND',
          cause:
            'The following package names do not match upgradable packages uploaded on this participant: [splice-dso-governance]',
          context: {},
          errorCategory: 11,
          grpcCodeValue: 5,
        }
      ),
    },
    {
      description: 'no version of the package that defines the template (in the message only)',
      error: walletError(
        -32603,
        'NO_TEMPLATES_FOR_PACKAGE_NAME_AND_QUALIFIED_NAME(11,3f9a2c1e): The following package-name/template qualified-name pairs do not reference any template-id uploaded on this participant: [(splice-dso-governance,Splice.DsoRules.VoteDelegation:VoteDelegation)]'
      ),
    },
  ])('finds no delegations if the validator has $description', async ({ error }) => {
    const { provider } = fakeWallet([], { activeContractsError: error });

    expect(await findVoteDelegations(provider, voter)).toEqual([]);
  });

  test.each([
    { code: 4001, kind: 'userRejected' },
    { code: 4100, kind: 'unauthorized' },
    { code: 4900, kind: 'disconnected' },
    { code: 4200, kind: 'unsupported' },
    { code: -32601, kind: 'unsupported' },
    { code: -32002, kind: 'unavailable' },
  ])('reports the wallet error $code as $kind, not as no delegations', async ({ code, kind }) => {
    const provider: Cip103Provider = {
      request: () => Promise.reject(walletError(code, 'The wallet says no')),
    };

    const result = findVoteDelegations(provider, voter);

    await expect(result).rejects.toBeInstanceOf(WalletRequestError);
    await expect(result).rejects.toMatchObject({ kind, code });
  });

  test('reports a ledger failure with its Canton error code', async () => {
    const { provider } = fakeWallet([], {
      activeContractsError: walletError(
        -32603,
        'The number of matching elements (51) is greater than the node limit (50). (ABORTED)',
        {
          code: 'JSON_API_MAXIMUM_LIST_ELEMENTS_NUMBER_REACHED',
          cause: 'The number of matching elements (51) is greater than the node limit (50).',
          context: {},
          errorCategory: 2,
          grpcCodeValue: 10,
        }
      ),
    });

    await expect(findVoteDelegations(provider, voter)).rejects.toMatchObject({
      kind: 'ledger',
      cantonErrorCode: 'JSON_API_MAXIMUM_LIST_ELEMENTS_NUMBER_REACHED',
    });
  });

  test('times out if the wallet does not answer', async () => {
    const provider: Cip103Provider = { request: () => new Promise(() => {}) };

    await expect(findVoteDelegations(provider, voter, { timeoutMs: 10 })).rejects.toMatchObject({
      kind: 'timeout',
    });
  });

  const withoutVoterParty = activeContractElement({
    contractId: 'cid-a',
    sv: svA,
    voterParty: voter,
  });
  withoutVoterParty.contractEntry.JsActiveContract.createdEvent.createArgument = { dso, sv: svA };
  test.each([
    {
      description: 'a ledger end that is not an offset',
      ledgerEnd: { offset: 'end' },
      contracts: [],
      message: 'GET /v2/state/ledger-end failed: unexpected answer',
    },
    {
      description: 'active contracts that are not a list',
      ledgerEnd: { offset: 42 },
      contracts: {},
      message: 'POST /v2/state/active-contracts failed: unexpected answer',
    },
    {
      description: 'a VoteDelegation without a voter party',
      ledgerEnd: { offset: 42 },
      contracts: [withoutVoterParty],
      message: 'VoteDelegation cid-a has an unexpected payload',
    },
    {
      description: 'a full page without a continuation token',
      ledgerEnd: { offset: 42 },
      contracts: [activeContractElement({ contractId: 'cid-a', sv: svA, voterParty: voter })],
      message: 'cannot read past page 1',
    },
  ])('rejects $description', async ({ ledgerEnd, contracts, message }) => {
    const provider = walletAnswering(ledgerEnd, contracts);

    await expect(findVoteDelegations(provider, voter, { pageSize: 1 })).rejects.toMatchObject({
      kind: 'invalidResponse',
      message: expect.stringContaining(message),
    });
  });

  test('names only the first problems of an answer that has many', async () => {
    const contracts = Array.from({ length: 100 }, (_, i) => ({
      contractEntry: { JsActiveContract: { createdEvent: { contractId: i } } },
    }));
    const provider = walletAnswering({ offset: 42 }, contracts);

    const error: unknown = await findVoteDelegations(provider, voter).catch(e => e);

    expect(error).toMatchObject({
      kind: 'invalidResponse',
      message: expect.stringContaining(
        '[0].contractEntry.JsActiveContract.createdEvent.contractId'
      ),
    });
    expect((error as Error).message.length).toBeLessThan(500);
  });
});

describe('toDelegatingSvs', () => {
  const delegation = (
    contractId: string,
    sv: string,
    createdAt: string = defaultCreatedAt,
    delegationDso: string = dso
  ): VoteDelegationContract => ({
    contractId: contractId as ContractId<VoteDelegation>,
    templateId: voteDelegationTemplateId,
    payload: { dso: delegationDso, sv, voterParty: voter },
    createdAt,
    synchronizerId,
  });

  test('gives one entry for each SV, with all its delegations, the most recent first', () => {
    const older = delegation('cid-a-older', svA, '2026-12-01T10:00:00.5Z');
    const newer = delegation('cid-a-newer', svA, '2026-12-03T10:00:00Z');
    const fromB = delegation('cid-b', svB);

    expect(toDelegatingSvs([fromB, older, newer], dsoRules)).toEqual([
      {
        sv: svA,
        svName: svAName,
        status: 'active',
        delegation: newer,
        delegations: [newer, older],
      },
      { sv: svB, svName: svBName, status: 'active', delegation: fromB, delegations: [fromB] },
    ]);
  });

  test('marks an offboarded SV', () => {
    const rules = {
      ...dsoRules,
      svs: dsoRules.svs.delete(svA),
      offboardedSvs: dsoRules.offboardedSvs.set(svA, {
        name: svAName,
        participantId: 'PAR::sv-a::1220aaaa',
      }),
    };
    const fromA = delegation('cid-a', svA);
    const fromB = delegation('cid-b', svB);

    expect(toDelegatingSvs([fromA, fromB], rules)).toEqual([
      { sv: svB, svName: svBName, status: 'active', delegation: fromB, delegations: [fromB] },
      { sv: svA, svName: svAName, status: 'offboarded', delegation: fromA, delegations: [fromA] },
    ]);
  });

  test('marks a party that is not an SV', () => {
    const fromNotAnSv = delegation('cid-x', 'not-an-sv::1220abcd');
    const fromA = delegation('cid-a', svA);

    expect(toDelegatingSvs([fromNotAnSv, fromA], dsoRules)).toEqual([
      { sv: svA, svName: svAName, status: 'active', delegation: fromA, delegations: [fromA] },
      {
        sv: 'not-an-sv::1220abcd',
        svName: undefined,
        status: 'unknown',
        delegation: fromNotAnSv,
        delegations: [fromNotAnSv],
      },
    ]);
  });

  test('leaves out delegations for another DSO', () => {
    const forOtherDso = delegation('cid-a', svA, defaultCreatedAt, 'DSO::1220ffff');

    expect(toDelegatingSvs([forOtherDso], dsoRules)).toEqual([]);
  });
});
