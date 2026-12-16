// Copyright © Splice contributors
import { ArchivedDevelopmentFundCouponStatusEnum } from '../models/models';

export const getDevelopmentFundEventTypeLabel = (
  status: ArchivedDevelopmentFundCouponStatusEnum
): string => {
  switch (status) {
    case 'claimed':
      return 'Claimed';
    case 'withdrawn':
      return 'Withdrawn';
    case 'rejected':
      return 'Rejected';
    case 'expired':
      return 'Expired';
    default:
      return status;
  }
};
