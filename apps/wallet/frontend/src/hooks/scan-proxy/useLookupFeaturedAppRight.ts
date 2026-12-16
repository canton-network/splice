// Copyright © Splice contributors
import { Contract } from '@canton-network/splice-common-frontend-utils';
import { useLookupFeaturedAppRightBuilder } from '@canton-network/splice-common-frontend/scan-api';
import { UseQueryResult } from '@tanstack/react-query';

import { FeaturedAppRight } from '@daml.js/splice-amulet/lib/Splice/Amulet/';

import { useValidatorScanProxyClient } from '../../contexts/ValidatorScanProxyContext';

const useLookupFeaturedAppRight = (
  primaryPartyId?: string
): UseQueryResult<Contract<FeaturedAppRight> | undefined> => {
  const scanClient = useValidatorScanProxyClient();

  return useLookupFeaturedAppRightBuilder(
    () => scanClient.lookupFeaturedAppRight(primaryPartyId!),
    primaryPartyId
  );
};

export default useLookupFeaturedAppRight;
