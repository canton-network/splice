// Copyright © Splice contributors
import { describe, expect, test } from 'vitest';

import { Cip103Provider, Cip103Request, ledgerApi, toWalletRequestError } from '../../dapp/cip103';
import { walletError } from '../mocks/fake-wallet';

describe('ledgerApi', () => {
  const ledgerEnd = { requestMethod: 'get', resource: '/v2/state/ledger-end' } as const;

  test("sends the request to the wallet's ledgerApi method and returns the answer", async () => {
    const requests: Cip103Request[] = [];
    const provider: Cip103Provider = {
      request: async args => {
        requests.push(args);
        return { offset: 7 };
      },
    };

    expect(await ledgerApi(provider, ledgerEnd)).toEqual({ offset: 7 });
    expect(requests).toEqual([{ method: 'ledgerApi', params: ledgerEnd }]);
  });

  test('fails with a WalletRequestError that names the request', async () => {
    const provider: Cip103Provider = {
      request: () => Promise.reject(walletError(4100, 'Not connected')),
    };

    await expect(ledgerApi(provider, ledgerEnd)).rejects.toMatchObject({
      name: 'WalletRequestError',
      kind: 'unauthorized',
      code: 4100,
      message: 'GET /v2/state/ledger-end failed: Not connected',
    });
  });

  test('fails the same way if the wallet throws instead of rejecting', async () => {
    const provider: Cip103Provider = {
      request: () => {
        throw new Error('Wallet not ready');
      },
    };

    await expect(ledgerApi(provider, ledgerEnd)).rejects.toMatchObject({
      kind: 'other',
      message: 'GET /v2/state/ledger-end failed: Wallet not ready',
    });
  });

  test('times out if the wallet does not answer', async () => {
    const provider: Cip103Provider = { request: () => new Promise(() => {}) };

    await expect(ledgerApi(provider, ledgerEnd, 10)).rejects.toMatchObject({
      kind: 'timeout',
      message: 'GET /v2/state/ledger-end failed: the wallet did not answer within 10 ms',
    });
  });
});

describe('toWalletRequestError', () => {
  test.each([
    [4001, 'userRejected'],
    [4100, 'unauthorized'],
    [4900, 'disconnected'],
    [4901, 'disconnected'],
    [4200, 'unsupported'],
    [-32601, 'unsupported'],
    [-32004, 'unsupported'],
    [-32002, 'unavailable'],
    [-32005, 'unavailable'],
    [-32602, 'other'],
    [-32603, 'other'],
  ])('tells the error code %i as %s', (code, kind) => {
    expect(toWalletRequestError(walletError(code, 'The wallet says no'))).toMatchObject({
      kind,
      code,
      cantonErrorCode: undefined,
    });
  });

  test('takes the Canton error code from the JSON Ledger API error the wallet passes on', () => {
    const error = walletError(-32603, 'Contract could not be found with id 00ab (NOT_FOUND)', {
      code: 'CONTRACT_NOT_FOUND',
      cause: 'Contract could not be found with id 00ab',
      context: {},
      errorCategory: 11,
    });

    expect(toWalletRequestError(error)).toMatchObject({
      kind: 'ledger',
      code: -32603,
      cantonErrorCode: 'CONTRACT_NOT_FOUND',
    });
  });

  test('takes the Canton error code from the message', () => {
    const error = new Error('CONTRACT_NOT_FOUND(11,1a2b3c4d): Contract could not be found');

    expect(toWalletRequestError(error)).toMatchObject({
      kind: 'ledger',
      code: undefined,
      cantonErrorCode: 'CONTRACT_NOT_FOUND',
    });
  });

  test('keeps the kind of a wallet error that also names a Canton error', () => {
    const error = walletError(-32002, 'Resource unavailable', {
      code: 'SERVICE_NOT_RUNNING',
      cause: 'The service is not running',
      context: {},
      errorCategory: 1,
    });

    expect(toWalletRequestError(error)).toMatchObject({
      kind: 'unavailable',
      cantonErrorCode: 'SERVICE_NOT_RUNNING',
    });
  });

  // Canton redacts these errors, so only the gRPC code tells them apart.
  test.each([
    { grpcCode: 'UNAUTHENTICATED', grpcCodeValue: 16, kind: 'unauthorized' },
    { grpcCode: 'PERMISSION_DENIED', grpcCodeValue: 7, kind: 'unauthorized' },
    { grpcCode: 'INTERNAL', grpcCodeValue: 13, kind: 'ledger' },
  ])('tells a redacted $grpcCode error of the ledger as $kind', ({ kind, ...grpc }) => {
    const cause = 'A security-sensitive error has been received';
    const error = walletError(-32603, `${cause} (${grpc.grpcCode})`, {
      code: 'NA',
      cause,
      context: {},
      errorCategory: -1,
      grpcCodeValue: grpc.grpcCodeValue,
    });

    expect(toWalletRequestError(error)).toMatchObject({ kind, code: -32603 });
  });

  test('reports anything else as other, and keeps it as the cause', () => {
    const typeError = new TypeError('Failed to fetch');
    // Error data that is not a Canton error, although it has a code.
    const notCanton = walletError(-32603, 'Internal error', { code: 'ECONNREFUSED' });

    expect(toWalletRequestError(typeError)).toMatchObject({
      kind: 'other',
      message: 'Failed to fetch',
      cause: typeError,
    });
    expect(toWalletRequestError(notCanton)).toMatchObject({
      kind: 'other',
      cantonErrorCode: undefined,
    });
    expect(toWalletRequestError('boom')).toMatchObject({ kind: 'other', message: 'boom' });
    expect(toWalletRequestError({ code: 4001 })).toMatchObject({
      kind: 'userRejected',
      message: 'the wallet gave no reason',
    });
  });
});
