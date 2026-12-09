// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
/* @ts-expect-error typings unavailable */
import { uuidv4 } from 'https://jslib.k6.io/k6-utils/1.4.0/index.js';

import { getTomorrowMs, jsonStringDecoder } from '../../utils';
import { HttpClient } from '../http';
import {
  AcceptTransferOfferResponse,
  CreateTransferOfferResponse,
  FeaturedAppRightSpec,
  GetAmuletRulesProxyResponse,
  GetBalanceResponse,
  GetDsoInfoProxyResponse,
  ListTransferOffersResponse,
  LookupFeaturedAppRightResponse,
  UserStatusResponse,
  acceptTransferOfferResponse,
  createTransferOfferResponse,
  getAmuletRulesProxyResponse,
  getBalanceResponse,
  getDsoInfoProxyResponse,
  listTransferOffersResponse,
  lookupFeaturedAppRightResponse,
  userStatusResponse,
} from './models';

// Receiver of all governance lock requests, see lockManagerParty in Splice.GovernanceLock
const lockManagerParty =
  'cip-127_lock-manager::1220000000000000000000000000000000000000000000000000000000000000abcd';

export class ValidatorClient {
  private http: HttpClient;
  public readonly validatorBaseUrl: string;

  private token: string;
  /** Expected featured app status
   * FeaturedAppRightSpec: this party should be featured with exactly the given config
   * false: this party should not be featured
   * undefined: do not attempt to modify the featured app status of this party
   */
  public featured: FeaturedAppRightSpec | false | undefined;
  private _partyId: string | undefined;

  private headers = (): Record<string, string> => ({
    'Content-Type': 'application/json',
    Authorization: `Bearer ${this.token}`,
  });

  constructor(
    validatorBaseUrl: string,
    token: string,
    featured: FeaturedAppRightSpec | false | undefined,
  ) {
    this.validatorBaseUrl = validatorBaseUrl;
    this.token = token;
    this.featured = featured;

    this.http = new HttpClient();
  }

  public partyId = (): string | undefined => {
    if (this._partyId) {
      return this._partyId;
    } else {
      const partyId = this.v0.wallet.userStatus()?.party_id;
      this._partyId = partyId; // cache result

      return partyId;
    }
  };

  public v0 = {
    // -*--- VALIDATOR APIS -------------------------------------------------------*-
    register: async (): Promise<void> => {
      try {
        await this.http.post.success(`${this.validatorBaseUrl}/api/validator/v0/register`, null, {
          headers: this.headers(),
        });
      } catch (error) {
        throw new Error(`Error registering validator: ${error}`);
      }
    },

    // -*--- SCAN PROXY APIS ------------------------------------------------------*-
    scanProxy: {
      getAmuletRules: (): GetAmuletRulesProxyResponse | undefined => {
        return this.http.get
          .success(`${this.validatorBaseUrl}/api/validator/v0/scan-proxy/amulet-rules`, null, {
            headers: this.headers(),
          })
          .then(resp => jsonStringDecoder(getAmuletRulesProxyResponse, resp.body));
      },
      getDsoInfo: (): GetDsoInfoProxyResponse | undefined => {
        return this.http.get
          .success(`${this.validatorBaseUrl}/api/validator/v1/scan-proxy/dso`, null, {
            headers: this.headers(),
          })
          .then(resp => jsonStringDecoder(getDsoInfoProxyResponse, resp.body));
      },
      lookupFeaturedAppRight: (
        providerPartyId: string,
      ): LookupFeaturedAppRightResponse | undefined => {
        return this.http.get
          .success(
            `${this.validatorBaseUrl}/api/validator/v0/scan-proxy/featured-apps/${encodeURIComponent(providerPartyId)}`,
            null,
            {
              headers: this.headers(),
              tags: {
                name: `${this.validatorBaseUrl}/api/validator/v0/scan-proxy/featured-apps/{provider_party_id}`,
              },
            },
          )
          .then(resp => jsonStringDecoder(lookupFeaturedAppRightResponse, resp.body));
      },
    },

    // -*--- WALLET APIS ----------------------------------------------------------*-
    wallet: {
      acceptTransferOffer: (transferOfferCid: string): AcceptTransferOfferResponse | undefined => {
        return this.http.post
          .success(
            `${this.validatorBaseUrl}/api/validator/v0/wallet/token-standard/transfers/${transferOfferCid}/accept`,
            null,
            {
              retry: (_, resp) => {
                if (resp?.error_code === 404) {
                  // We wait for the transfer offer to appear first so if we get a 404 there is no point in retrying.
                  return false;
                }
                // Overapproximate everything else and try to retry
                return true;
              },
              headers: this.headers(),
              tags: {
                name: `${this.validatorBaseUrl}/api/validator/v0/wallet/token-standard/transfers/${transferOfferCid}/accept`,
              },
            },
          )
          .then(resp => jsonStringDecoder(acceptTransferOfferResponse, resp.body));
      },
      getBalance: (): GetBalanceResponse | undefined => {
        return this.http.get
          .success(`${this.validatorBaseUrl}/api/validator/v0/wallet/balance`, null, {
            headers: this.headers(),
          })
          .then(resp => jsonStringDecoder(getBalanceResponse, resp.body));
      },
      createTransferOffer: (
        amount: string,
        receiver_party_id: string,
      ): CreateTransferOfferResponse | undefined => {
        const tracking_id = uuidv4();

        return this.http.post
          .success(
            `${this.validatorBaseUrl}/api/validator/v0/wallet/token-standard/transfers`,
            JSON.stringify({
              amount,
              tracking_id,
              receiver_party_id,
              description: 'createTransfer from load tester',
              expires_at: getTomorrowMs(),
            }),
            {
              retry: (_, resp) => {
                if (resp?.body?.includes('DUPLICATE_COMMAND')) {
                  // retry will never succeed
                  return false;
                }
                // Overapproximate everything else and try to retry
                return true;
              },
              headers: this.headers(),
            },
          )
          .then(resp => jsonStringDecoder(createTransferOfferResponse, resp.body));
      },
      // Creates (or merges into) a full featured app lock of the user's party for the provider
      createFeaturedAppLock: (
        amount: string,
        providerPartyId: string,
      ): CreateTransferOfferResponse | undefined => {
        const tracking_id = uuidv4();

        return this.http.post
          .success(
            `${this.validatorBaseUrl}/api/validator/v0/wallet/token-standard/transfers`,
            JSON.stringify({
              amount,
              tracking_id,
              receiver_party_id: lockManagerParty,
              description: `cip-127/memo:request=create-lock&lock-kind=fa-lock&lock-subject=${providerPartyId}`,
              expires_at: getTomorrowMs(),
            }),
            // A later iteration checks the locked amount again and retries
            { retry: false, headers: this.headers() },
          )
          .then(resp => jsonStringDecoder(createTransferOfferResponse, resp.body));
      },
      listTransferOffers: (): ListTransferOffersResponse | undefined => {
        return this.http.get
          .success(
            `${this.validatorBaseUrl}/api/validator/v0/wallet/token-standard/transfers`,
            null,
            {
              headers: this.headers(),
            },
          )
          .then(resp => jsonStringDecoder(listTransferOffersResponse, resp.body));
      },
      // Returns whether the tap succeeded
      tap: (amount: string): boolean => {
        return this.http.post
          .success(
            `${this.validatorBaseUrl}/api/validator/v0/wallet/tap`,
            JSON.stringify({ amount }),
            {
              retry: false,
              headers: this.headers(),
            },
          )
          .then(resp => resp.status === 200);
      },
      userStatus: (): UserStatusResponse | undefined => {
        return this.http.get
          .success(`${this.validatorBaseUrl}/api/validator/v0/wallet/user-status`, null, {
            headers: this.headers(),
          })
          .then(resp => jsonStringDecoder(userStatusResponse, resp.body));
      },
      selfGrantFeatureAppRight: (spec: FeaturedAppRightSpec): void => {
        this.http.post.success(
          `${this.validatorBaseUrl}/api/validator/v0/wallet/self-grant-feature-app-right`,
          // undefined fields are omitted
          JSON.stringify({
            app_kind: spec.kind,
            activity_weight: spec.weight?.toString(),
            ops_party_ids: spec.opsParties,
          }),
          { retry: false, headers: this.headers() },
        );
      },
      cancelFeaturedAppRights: (): void => {
        this.http.delete.success(
          `${this.validatorBaseUrl}/api/validator/v0/wallet/cancel-featured-app-rights`,
          null,
          { retry: false, headers: this.headers() },
        );
      },
    },
  };
}
