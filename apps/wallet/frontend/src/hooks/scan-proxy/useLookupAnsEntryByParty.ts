// Copyright © Splice contributors
import { useLookupAnsEntryByPartyFromResponse } from '@canton-network/splice-common-frontend/scan-api';
import { UseQueryResult } from '@tanstack/react-query';
import { AnsEntry } from '@canton-network/scan-openapi';

import { useValidatorScanProxyClient } from '../../contexts/ValidatorScanProxyContext';

const useLookupAnsEntryByParty = (party?: string): UseQueryResult<AnsEntry | null> => {
  const scanClient = useValidatorScanProxyClient();

  return useLookupAnsEntryByPartyFromResponse(p => scanClient.lookupAnsEntryByParty(p), party);
};

export default useLookupAnsEntryByParty;
