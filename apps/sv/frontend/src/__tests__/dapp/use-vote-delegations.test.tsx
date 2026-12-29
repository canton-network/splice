// Copyright © Splice contributors
import * as openapi from '@canton-network/scan-openapi';
import { dsoInfo } from '@canton-network/splice-common-test-handlers';
import { DsoRules } from '@daml.js/splice-dso-governance/lib/Splice/DsoRules/module';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, renderHook, waitFor } from '@testing-library/react';
import { http, HttpResponse } from 'msw';
import { ReactNode } from 'react';
import { describe, expect, test, vi } from 'vitest';

import { GovernanceReadClientProvider } from '../../contexts/GovernanceReadClientContext';
import { useDsoInfos } from '../../contexts/SvContext';
import { Cip103Provider, Cip103Request } from '../../dapp/cip103';
import { scanGovernanceReadClient } from '../../dapp/scanGovernanceReadClient';
import { useVoteDelegations } from '../../dapp/useVoteDelegations';
import { SvConfigProvider } from '../../utils';
import { enableDappMode } from '../helpers';
import { fakeWallet, walletError } from '../mocks/fake-wallet';
import { scanUrl, server } from '../setup/setup';

const dsoRules = DsoRules.decoder.runWithException(dsoInfo.dso_rules.contract.payload);
const [[svA, { name: svAName }], [svB, { name: svBName }]] = dsoRules.svs.entriesArray();
const voter = 'voter::12204f1c4d4a9d2a0cfe1f0bb1a3e8c2b7a4fd1d9c6c2f73b5a8e6d0b1c9e7f2a3b4';

// Renders the hook in dApp mode, with the DsoRules from the mocked Scan.
const renderWithDappProviders = <T,>(hook: () => T) => {
  enableDappMode();
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false, gcTime: 0 } } });
  const client = scanGovernanceReadClient(
    new openapi.ScanApi(
      openapi.createConfiguration({ baseServer: new openapi.ServerConfiguration(scanUrl, {}) })
    )
  );
  const wrapper = ({ children }: { children: ReactNode }) => (
    <SvConfigProvider>
      <QueryClientProvider client={queryClient}>
        <GovernanceReadClientProvider client={client}>{children}</GovernanceReadClientProvider>
      </QueryClientProvider>
    </SvConfigProvider>
  );
  return renderHook(hook, { wrapper });
};

describe('useVoteDelegations', () => {
  test('lists the SVs the voter party holds delegations from, with their status', async () => {
    const { provider } = fakeWallet([
      { contractId: 'cid-b', sv: svB, voterParty: voter },
      { contractId: 'cid-x', sv: 'not-an-sv::1220abcd', voterParty: voter },
      { contractId: 'cid-a', sv: svA, voterParty: voter },
    ]);

    const { result } = renderWithDappProviders(() => useVoteDelegations(provider, voter));

    await waitFor(() => expect(result.current.isSuccess).toBe(true));
    expect(
      result.current.data?.map(({ sv, svName, status, delegation }) => ({
        sv,
        svName,
        status,
        contractId: delegation.contractId,
      }))
    ).toEqual([
      { sv: svA, svName: svAName, status: 'active', contractId: 'cid-a' },
      { sv: svB, svName: svBName, status: 'active', contractId: 'cid-b' },
      { sv: 'not-an-sv::1220abcd', svName: undefined, status: 'unknown', contractId: 'cid-x' },
    ]);
  });

  test('marks an SV that the DsoRules on Scan list as offboarded', async () => {
    const payload = dsoInfo.dso_rules.contract.payload as unknown as {
      svs: [string, unknown][];
      offboardedSvs: [string, unknown][];
    };
    const svBOffboarded = {
      ...dsoInfo,
      dso_rules: {
        ...dsoInfo.dso_rules,
        contract: {
          ...dsoInfo.dso_rules.contract,
          payload: {
            ...payload,
            svs: payload.svs.filter(([party]) => party !== svB),
            offboardedSvs: [[svB, { name: svBName, participantId: 'PAR::sv-b::1220bbbb' }]],
          },
        },
      },
    };
    server.use(http.get(`${scanUrl}/v1/dso`, () => HttpResponse.json(svBOffboarded)));
    const { provider } = fakeWallet([
      { contractId: 'cid-a', sv: svA, voterParty: voter },
      { contractId: 'cid-b', sv: svB, voterParty: voter },
    ]);

    const { result } = renderWithDappProviders(() => useVoteDelegations(provider, voter));

    await waitFor(() => expect(result.current.isSuccess).toBe(true));
    expect(result.current.data?.map(({ sv, svName, status }) => ({ sv, svName, status }))).toEqual([
      { sv: svA, svName: svAName, status: 'active' },
      { sv: svB, svName: svBName, status: 'offboarded' },
    ]);
  });

  test('waits for a wallet and a voter party', async () => {
    const { provider, requests } = fakeWallet([]);

    const { result } = renderWithDappProviders(() => ({
      dsoInfos: useDsoInfos(),
      withoutWallet: useVoteDelegations(undefined, voter),
      withoutParty: useVoteDelegations(provider, undefined),
    }));

    await waitFor(() => expect(result.current.dsoInfos.isSuccess).toBe(true));
    for (const query of [result.current.withoutWallet, result.current.withoutParty]) {
      expect(query.isPending).toBe(true);
      expect(query.fetchStatus).toBe('idle');
    }
    expect(requests).toEqual([]);
  });

  test('asks a wallet whose user declined again only on demand', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const { provider: wallet } = fakeWallet([{ contractId: 'cid-a', sv: svA, voterParty: voter }]);
    const requests: Cip103Request[] = [];
    let declines = true;
    const provider: Cip103Provider = {
      request: args => {
        requests.push(args);
        return declines
          ? Promise.reject(walletError(4001, 'The user rejected the request'))
          : wallet.request(args);
      },
    };

    const { result } = renderWithDappProviders(() => useVoteDelegations(provider, voter));

    await waitFor(() => expect(result.current.isError).toBe(true));
    expect(result.current.error).toMatchObject({ kind: 'userRejected', code: 4001 });

    // The user comes back to the page, the network comes back, and time passes.
    await act(async () => {
      window.dispatchEvent(new Event('visibilitychange'));
      window.dispatchEvent(new Event('offline'));
      window.dispatchEvent(new Event('online'));
      await vi.advanceTimersByTimeAsync(5 * 60_000);
    });
    expect(requests).toHaveLength(1);

    declines = false;
    void result.current.refetch();
    await waitFor(() => expect(result.current.data?.map(d => d.sv)).toEqual([svA]));

    // From then on it reads them regularly again.
    const requestsSoFar = requests.length;
    await act(() => vi.advanceTimersByTimeAsync(60_000));
    expect(requests.length).toBeGreaterThan(requestsSoFar);
  });

  test('tries again if the wallet is unavailable', async () => {
    const { provider: wallet, requests } = fakeWallet([
      { contractId: 'cid-a', sv: svA, voterParty: voter },
    ]);
    let failures = 0;
    const provider: Cip103Provider = {
      request: args =>
        failures++ === 0
          ? Promise.reject(walletError(-32002, 'Resource unavailable'))
          : wallet.request(args),
    };

    const { result } = renderWithDappProviders(() => useVoteDelegations(provider, voter));

    await waitFor(() => expect(result.current.isSuccess).toBe(true), { timeout: 5000 });
    expect(result.current.data?.map(d => d.sv)).toEqual([svA]);
    expect(requests.map(r => r.params.resource)).toEqual([
      '/v2/state/ledger-end',
      '/v2/state/active-contracts',
    ]);
  });
});
