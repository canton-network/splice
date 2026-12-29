// Copyright © Splice contributors

/**
 * The CIP-103 `ledgerApi` request: one JSON Ledger API call, which the wallet makes to the
 * validator that hosts the connected party, with that party's rights.
 */
export interface LedgerApiRequest {
  requestMethod: 'get' | 'post';
  /**
   * The JSON Ledger API path, such as `/v2/state/ledger-end`, without a query string: the Wallet
   * Gateway accepts only the paths of the JSON Ledger API here.
   */
  resource: string;
  query?: Record<string, string>;
  body?: Record<string, unknown>;
}

/** A request the dApp sends to a CIP-103 wallet. */
export type Cip103Request = { method: 'ledgerApi'; params: LedgerApiRequest };

/**
 * The part of a CIP-103 provider that the dApp uses. The connected provider of the dApp SDK
 * (`sdk.getConnectedProvider()`) and a provider a wallet injects into the page both have it.
 */
export interface Cip103Provider {
  request(args: Cip103Request): Promise<unknown>;
}

/**
 * Why a wallet request failed:
 * - `userRejected`: the user declined the request in the wallet (EIP-1193 code 4001).
 * - `unauthorized`: the dApp is not connected, or the session does not allow the request (4100), or
 *   the ledger denies the wallet access.
 * - `disconnected`: the wallet is not connected to the network (4900, 4901).
 * - `unsupported`: the wallet does not support the method (4200, -32601, -32004).
 * - `unavailable`: the wallet or the validator cannot serve the request now; a retry may succeed
 *   (-32002, -32005).
 * - `timeout`: the wallet did not answer in time.
 * - `ledger`: the ledger rejected the request; `cantonErrorCode` says why.
 * - `invalidResponse`: the answer is not what the JSON Ledger API returns.
 * - `other`: anything else.
 */
export type WalletErrorKind =
  | 'userRejected'
  | 'unauthorized'
  | 'disconnected'
  | 'unsupported'
  | 'unavailable'
  | 'timeout'
  | 'ledger'
  | 'invalidResponse'
  | 'other';

export class WalletRequestError extends Error {
  readonly kind: WalletErrorKind;
  /** The JSON-RPC error code of the wallet's answer, if there was one. */
  readonly code: number | undefined;
  /** The Canton error code, such as `PACKAGE_NAMES_NOT_FOUND`, if the ledger rejected the request. */
  readonly cantonErrorCode: string | undefined;

  constructor(
    kind: WalletErrorKind,
    message: string,
    details: { code?: number; cantonErrorCode?: string; cause?: unknown } = {}
  ) {
    super(message, { cause: details.cause });
    this.name = 'WalletRequestError';
    this.kind = kind;
    this.code = details.code;
    this.cantonErrorCode = details.cantonErrorCode;
  }
}

/** How long to wait for the wallet's answer to one request. */
export const DEFAULT_WALLET_TIMEOUT_MS = 30_000;

const errorKindOfRpcCode = (code: number): WalletErrorKind | undefined => {
  switch (code) {
    case 4001:
      return 'userRejected';
    case 4100:
      return 'unauthorized';
    case 4900:
    case 4901:
      return 'disconnected';
    case 4200:
    case -32601:
    case -32004:
      return 'unsupported';
    case -32002:
    case -32005:
      return 'unavailable';
    default:
      return undefined;
  }
};

const isRecord = (value: unknown): value is Record<string, unknown> =>
  typeof value === 'object' && value !== null;

// How a Canton error starts in a gRPC status message: `PACKAGE_NAMES_NOT_FOUND(11,4a1f2b3c): ...`
const cantonErrorInText = /\b([A-Z][A-Z0-9_]+)\(\d+,[^)]*\)/;

// The Wallet Gateway passes the JSON Ledger API's error, a `JsCantonError` with the error code
// and its category, on as the error's `data`; other wallets may only keep the message.
const cantonErrorCodeOf = (data: unknown, message: string): string | undefined => {
  if (isRecord(data) && typeof data.code === 'string' && typeof data.errorCategory === 'number') {
    return data.code;
  }
  const texts = [message, isRecord(data) ? data.cause : data];
  for (const text of texts) {
    const match = typeof text === 'string' ? cantonErrorInText.exec(text) : null;
    if (match) {
      return match[1];
    }
  }
  return undefined;
};

// Whether the ledger denied access because of the wallet's token or rights. Canton redacts these
// errors (their error code is `NA`), so only the gRPC code in the `JsCantonError` tells them apart:
// UNAUTHENTICATED or PERMISSION_DENIED.
const isAccessDenied = (data: unknown): boolean =>
  isRecord(data) && (data.grpcCodeValue === 16 || data.grpcCodeValue === 7);

/**
 * Turns whatever a wallet request failed with into a `WalletRequestError`, from the EIP-1193 or
 * JSON-RPC error code, or the Canton error the wallet passes on.
 */
export const toWalletRequestError = (error: unknown, request?: string): WalletRequestError => {
  if (error instanceof WalletRequestError) {
    return error;
  }
  const fields = isRecord(error) ? error : {};
  const code = typeof fields.code === 'number' ? fields.code : undefined;
  const message =
    typeof fields.message === 'string'
      ? fields.message
      : isRecord(error)
        ? 'the wallet gave no reason'
        : String(error);
  const cantonErrorCode = cantonErrorCodeOf(fields.data, message);
  const kind =
    (code === undefined ? undefined : errorKindOfRpcCode(code)) ??
    (isAccessDenied(fields.data)
      ? 'unauthorized'
      : cantonErrorCode === undefined
        ? 'other'
        : 'ledger');
  return new WalletRequestError(kind, request ? `${request} failed: ${message}` : message, {
    code,
    cantonErrorCode,
    cause: error,
  });
};

/**
 * Makes one JSON Ledger API call through the wallet and returns the JSON Ledger API's answer.
 * Fails with a `WalletRequestError`, also if the wallet does not answer within `timeoutMs`.
 */
export const ledgerApi = async (
  provider: Cip103Provider,
  params: LedgerApiRequest,
  timeoutMs: number = DEFAULT_WALLET_TIMEOUT_MS
): Promise<unknown> => {
  const request = `${params.requestMethod.toUpperCase()} ${params.resource}`;
  let timer: ReturnType<typeof setTimeout> | undefined;
  const timeout = new Promise<never>((_, reject) => {
    timer = setTimeout(
      () =>
        reject(
          new WalletRequestError(
            'timeout',
            `${request} failed: the wallet did not answer within ${timeoutMs} ms`
          )
        ),
      timeoutMs
    );
  });
  try {
    return await Promise.race([provider.request({ method: 'ledgerApi', params }), timeout]);
  } catch (error) {
    throw toWalletRequestError(error, request);
  } finally {
    clearTimeout(timer);
  }
};
