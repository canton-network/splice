// Copyright © Splice contributors
import { useQuery, UseQueryResult } from '@tanstack/react-query';
import { useWalletClient } from '../contexts/WalletServiceContext';

interface WalletFeatureSupport {
  tokenStandard: boolean;
  transferPreapprovalDescription: boolean;
}
export const useFeatureSupport = (): UseQueryResult<WalletFeatureSupport> => {
  const walletClient = useWalletClient();
  return useQuery({
    queryKey: ['featureSupport'],
    queryFn: async () => {
      const result = await walletClient.featureSupport();
      return {
        tokenStandard: result.token_standard,
        transferPreapprovalDescription: result.transfer_preapproval_description,
      };
    },
  });
};
