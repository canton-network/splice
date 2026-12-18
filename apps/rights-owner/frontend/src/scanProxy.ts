// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

import {
  ApiException,
  createConfiguration,
  ResponseContext,
  ScanProxyApi,
  ServerConfiguration,
  wrapHttpLibrary,
} from '@canton-network/scan-proxy-openapi';
import { z } from 'zod';

import { type Contract, contract, type Owner, owner } from './model';

const ansEntry = z.object({ name: z.string(), user: z.string() });
type AnsEntry = z.infer<typeof ansEntry>;
const ownersResponse = z.object({ sv_rights_owners: z.array(owner) });
const rulesResponse = z.object({ dso_rules: contract, dso_party_id: z.string() });

export type ScanProxy = {
  owners: (party: string, signal?: AbortSignal) => Promise<Owner[]>;
  rules: () => Promise<{ dso_rules: Contract; dso_party_id: string }>;
  search: (name: string, signal: AbortSignal) => Promise<AnsEntry[]>;
  lookup: (name: string, signal: AbortSignal) => Promise<AnsEntry | null>;
};

export function createScanProxy(baseUrl: string, accessToken: string): ScanProxy {
  const configuration = createConfiguration({
    baseServer: new ServerConfiguration(baseUrl.replace(/\/$/, ''), {}),
    promiseMiddleware: [
      {
        pre: async request => {
          request.setHeaderParam('Authorization', `Bearer ${accessToken}`);
          return request;
        },
        post: async response => {
          const contentType = response.getParsedHeader('content-type')[''];
          if (contentType === 'text/html') {
            throw new Error(
              'The Validator URL returned an HTML page. Check the validator URL in config.js and the /api/validator proxy route.'
            );
          }
          if (response.httpStatusCode >= 400 && contentType !== 'application/json') {
            throw new Error(`Validator Scan Proxy returned HTTP ${response.httpStatusCode}.`);
          }
          if (response.httpStatusCode < 300 && contentType !== 'application/json') {
            throw new Error(
              'Expected JSON from the Validator Scan Proxy. Check the validator URL in config.js.'
            );
          }
          return response;
        },
      },
    ],
  });

  // The generated fetch transport has no AbortSignal option.
  function client(signal?: AbortSignal) {
    return new ScanProxyApi({
      ...configuration,
      httpApi: wrapHttpLibrary({
        async send(request) {
          const response = await fetch(request.getUrl(), {
            method: request.getHttpMethod(),
            headers: request.getHeaders(),
            body: request.getBody(),
            signal,
          });
          return new ResponseContext(response.status, Object.fromEntries(response.headers), {
            text: () => response.text(),
            binary: () => response.blob(),
          });
        },
      }),
    });
  }

  return {
    async owners(party: string, signal?: AbortSignal) {
      const result = await request(() => client(signal).listSvRightsOwnersByParty(party));
      return ownersResponse.parse(result).sv_rights_owners;
    },

    async rules() {
      return rulesResponse.parse(await request(() => client().getDsoInfoV1()));
    },

    async search(name: string, signal: AbortSignal) {
      const result = await request(() => client(signal).listAnsEntries(20, name));
      return z.object({ entries: z.array(ansEntry) }).parse(result).entries;
    },

    async lookup(name: string, signal: AbortSignal) {
      const result = await request(() => client(signal).lookupAnsEntryByName(name), true);
      return result === null ? null : ansEntry.parse(result.entry);
    },
  };
}

async function request<T>(send: () => Promise<T>): Promise<T>;
async function request<T>(send: () => Promise<T>, allowMissing: true): Promise<T | null>;
async function request<T>(send: () => Promise<T>, allowMissing = false): Promise<T | null> {
  try {
    return await send();
  } catch (error) {
    if (error instanceof ApiException) {
      if (allowMissing && error.code === 404) {
        return null;
      }
      throw new Error(`Validator Scan Proxy returned HTTP ${error.code}.`, { cause: error });
    }
    if (error instanceof SyntaxError) {
      throw new Error('The Validator Scan Proxy returned invalid JSON.', { cause: error });
    }
    throw error;
  }
}
