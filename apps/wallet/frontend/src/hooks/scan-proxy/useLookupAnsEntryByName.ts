// Copyright © Splice contributors
import { useLookupAnsEntryByNameFromResponse } from '@canton-network/splice-common-frontend/scan-api';
import { UseQueryResult } from '@tanstack/react-query';
import { AnsEntry } from '@canton-network/scan-openapi';

import { useValidatorScanProxyClient } from '../../contexts/ValidatorScanProxyContext';

const useLookupAnsEntryByName = (
  name: string,
  enabled: boolean = true,
  retryWhenNotFound: boolean = false,
  retry: number = 3
): UseQueryResult<AnsEntry | null> => {
  const scanClient = useValidatorScanProxyClient();

  return useLookupAnsEntryByNameFromResponse(
    name => scanClient.lookupAnsEntryByName(name),
    name,
    enabled,
    retryWhenNotFound,
    retry
  );
};

export default useLookupAnsEntryByName;
