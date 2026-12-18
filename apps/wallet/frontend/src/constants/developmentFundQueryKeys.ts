// Copyright © Splice contributors

export const DEVELOPMENT_FUND_QUERY_KEYS = {
  activeCoupons: ['activeDevelopmentFundCoupons'] as const,
  couponHistory: ['developmentFundCouponHistory'] as const,
  unclaimedTotal: ['scan-api', 'listUnclaimedDevelopmentFundCoupons', 'total'] as const,
} as const;
