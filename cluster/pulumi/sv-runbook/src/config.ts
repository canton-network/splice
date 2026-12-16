// Copyright © Splice contributors
import { configForSv, svRunbookConfig } from '@canton-network/splice-pulumi-common-sv';

export type SvAppConfig = {
  onboardingName: string;
  disableOnboardingParticipantPromotionDelay: boolean;
  svIdKeyGcpSecret: string;
};

export type ValidatorAppConfig = {
  walletUserName: string;
};

export function buildSvAppConfig(disableOnboardingParticipantPromotionDelay: boolean): SvAppConfig {
  const name = svRunbookConfig.nodeName;
  const configFromYaml = configForSv(name);
  const svIdKeyGcpSecret = configFromYaml?.svApp?.svIdKeyGcpSecret ?? name.replace('-', '') + '-id';

  return {
    onboardingName: svRunbookConfig.onboardingName,
    disableOnboardingParticipantPromotionDelay,
    svIdKeyGcpSecret,
  };
}
