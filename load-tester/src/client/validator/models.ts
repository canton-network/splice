// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';

const contract = z.object({
  template_id: z.string(),
  contract_id: z.string(),
  created_event_blob: z.string(),
  created_at: z.string(),
});

export const acceptTransferOfferResponse = z.object({});

export type AcceptTransferOfferResponse = z.infer<typeof acceptTransferOfferResponse>;

export const createTransferOfferResponse = z.object({
  output: z.object({
    transfer_instruction_cid: z.string(),
  }),
});

export type CreateTransferOfferResponse = z.infer<typeof createTransferOfferResponse>;

export const getBalanceResponse = z.object({
  round: z.number(),
  effective_unlocked_qty: z.string(),
  effective_locked_qty: z.string(),
  total_holding_fees: z.string(),
});

export type GetBalanceResponse = z.infer<typeof getBalanceResponse>;

// An AmuletTransferInstruction contract, with only the payload fields we need
const transferOfferContract = contract.extend({
  payload: z.object({
    transfer: z.object({
      sender: z.string(),
      amount: z.string(),
    }),
  }),
});

export const listTransferOffersResponse = z.object({
  transfers: z.array(transferOfferContract),
});

export type ListTransferOffersResponse = z.infer<typeof listTransferOffersResponse>;

export const featuredAppKind = z.enum(['basic', 'asset_moving', 'asset']);

export type FeaturedAppKind = z.infer<typeof featuredAppKind>;

export const userStatusResponse = z.object({
  party_id: z.string(),
  user_onboarded: z.boolean(),
  user_wallet_installed: z.boolean(),
  has_featured_app_right: z.boolean(),
});

export type UserStatusResponse = z.infer<typeof userStatusResponse>;

// Only the fields we need of a Splice.Amulet:FeaturedAppRight contract, in the Daml JSON encoding.
// Unset optional fields are null. Unknown values don't fail the decoding.
export const lookupFeaturedAppRightResponse = z.object({
  featured_app_right: z
    .object({
      payload: z.object({
        appKind: z.string().nullish(),
        activityWeight: z.string().nullish(),
        opsParties: z.array(z.string()).nullish(),
      }),
    })
    .optional(),
});

export type LookupFeaturedAppRightResponse = z.infer<typeof lookupFeaturedAppRightResponse>;

// Only the fields we need of the Splice.AmuletRules:AmuletRules contract
export const getAmuletRulesProxyResponse = z.object({
  amulet_rules: z.object({
    contract: z.object({
      payload: z.object({
        configSchedule: z.object({
          initialValue: z.object({
            packageConfig: z.object({
              wallet: z.string(),
            }),
          }),
        }),
      }),
    }),
  }),
});

export type GetAmuletRulesProxyResponse = z.infer<typeof getAmuletRulesProxyResponse>;

// Only the fields we need of GET /v1/scan-proxy/dso, in the Daml JSON encoding
export const getDsoInfoProxyResponse = z.object({
  latest_mining_round: z.object({
    contract: z.object({ payload: z.object({ amuletPrice: z.string() }) }),
  }),
  amulet_rules: z.object({
    contract: z.object({
      payload: z.object({
        configSchedule: z.object({
          initialValue: z.object({
            governanceLockConfig: z
              .object({
                minimumLockAmount: z.string().nullish(),
              })
              .nullish(),
          }),
        }),
      }),
    }),
  }),
  dso_rules: z.object({
    contract: z.object({
      payload: z.object({
        config: z.object({
          governanceLockManagementConfig: z
            .object({
              featuredAppBasicLockThreshold: z.string().nullish(),
              featuredAppAssetMovingLockThreshold: z.string().nullish(),
              featuredAppAssetLockThreshold: z.string().nullish(),
            })
            .nullish(),
        }),
      }),
    }),
  }),
});

export type GetDsoInfoProxyResponse = z.infer<typeof getDsoInfoProxyResponse>;

export const damlFeaturedAppKinds: Record<FeaturedAppKind, string> = {
  basic: 'FAK_Basic',
  asset_moving: 'FAK_AssetMoving',
  asset: 'FAK_Asset',
};

/** The wanted configuration of a featured app right, unset fields are left to the Daml defaults */
export type FeaturedAppRightSpec = {
  kind?: FeaturedAppKind;
  weight?: number;
  opsParties?: string[];
  /** Whether the provider keeps a governance lock at the lock threshold of its app kind */
  lock: boolean;
};
