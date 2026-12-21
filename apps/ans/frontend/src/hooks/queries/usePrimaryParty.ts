// Copyright © Splice contributors
import { useUserStatus } from './useUserStatus';

// A hook to fetch the primary party ID via the wallet userStatus API
export const usePrimaryParty = (): string | undefined => {
  const userStatusQuery = useUserStatus();
  return userStatusQuery.data?.partyId;
};
