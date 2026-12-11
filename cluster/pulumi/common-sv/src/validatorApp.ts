// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import { EnvVarConfig } from '@canton-network/splice-pulumi-common';

import { SingleSvConfiguration } from './singleSvConfig';

export function valuesForSvValidatorApp(config: SingleSvConfiguration): {
  additionalEnvVars: EnvVarConfig[];
} {
  const participantPruningConfig = config.pruning?.participant?.enabled
    ? [
        {
          name: 'ADDITIONAL_CONFIG_PARTICIPANT_PRUNING',
          value: `canton.validator-apps.validator_backend.participant-pruning-schedule {
                    cron = "${config.pruning.participant.cron}"
                    max-duration = "${config.pruning.participant.maxDuration}"
                    retention = "${config.pruning.participant.retentionPeriod}"
                  }`,
        },
      ]
    : [];
  const additionalPackagesToUnvetConfig =
    config.validatorApp?.additionalPackagesToUnvet &&
    Object.keys(config.validatorApp.additionalPackagesToUnvet).length > 0
      ? [
          {
            name: 'ADDITIONAL_CONFIG_ADDITIONAL_PACKAGES_TO_UNVET',
            value: Object.entries(config.validatorApp.additionalPackagesToUnvet)
              .map(
                ([pkgName, versions]) =>
                  `canton.validator-apps.validator_backend.additional-packages-to-unvet.${JSON.stringify(pkgName)} = [${versions.map(v => JSON.stringify(v)).join(', ')}]`
              )
              .join('\n'),
          },
        ]
      : [];
  // if you add a top level field here that is an object make sure to handle merging it in the caller
  return {
    additionalEnvVars: (config.validatorApp?.additionalEnvVars || [])
      .concat(participantPruningConfig)
      .concat(additionalPackagesToUnvetConfig),
  };
}
