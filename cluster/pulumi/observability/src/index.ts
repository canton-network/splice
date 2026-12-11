// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import * as k8s from '@pulumi/kubernetes';
import { enableGcpAlerts, ExactNamespace } from '@canton-network/splice-pulumi-common';
import { allSvsConfiguration } from '@canton-network/splice-pulumi-common-sv/src/singleSvConfig';

import { installCloudArmorRejectionsMetrics } from './cloudArmorMetrics';
import { cloudArmorConfig, monitoringConfig } from './config';
import {
  getNotificationChannel,
  installBqAppendFailedAlert,
  installBulkStorageCommittedDeletesAlert,
  installCloudSQLMaintenanceUpdateAlerts,
  installCloudSqlTxIdUtilizationAlert,
  installClusterMaintenanceUpdateAlerts,
  installNatAlerts,
  installGcpLoggingAlerts,
  installGcpQuotaAlerts,
  installLegacyBqMaxStalenessAlert,
  installLoggedSecretsAlerts,
  installSequencerForkDetectedAlert,
  installSequencerParticipantRegistrationAlert,
  installTopologyKeyMonitorAlerts,
} from './gcpAlerts';
import { istioMonitoring } from './istio';
import { configureObservability } from './observability';

const namespaceName = 'observability';

const namespace: ExactNamespace = {
  ns: new k8s.core.v1.Namespace(
    namespaceName,
    {
      metadata: {
        name: namespaceName,
        // istio really doesn't play well with prometheus
        // it seems to  modify the scraping calls from prometheus and change labels/include extra time series that make no sense
        labels: { 'istio-injection': 'disabled' },
      },
    },
    {
      aliases: [
        { name: 'observabilty' }, // Legacy typo
      ],
    }
  ),
  logicalName: namespaceName,
};
const observability = configureObservability(namespace);
istioMonitoring(namespace, [observability]);
// Used by the Cloud Armor dashboard and Grafana alerts.
if (cloudArmorConfig.enabled && cloudArmorConfig.logging.enabled) {
  installCloudArmorRejectionsMetrics();
}
const notificationChannel = getNotificationChannel();
if (notificationChannel) {
  // Fire regardless of enableAlerts/clusterIsResetPeriodically: a sequencer fork must never go
  // unnoticed
  installSequencerForkDetectedAlert(notificationChannel);
}
if (enableGcpAlerts) {
  if (notificationChannel) {
    installGcpLoggingAlerts(notificationChannel);
    installTopologyKeyMonitorAlerts(notificationChannel);
    installClusterMaintenanceUpdateAlerts(notificationChannel);
    if (monitoringConfig.alerting.alerts.cloudSql.maintenance) {
      installCloudSQLMaintenanceUpdateAlerts(notificationChannel);
    }
    if (monitoringConfig.alerting.loggedSecretsFilter) {
      installLoggedSecretsAlerts(notificationChannel);
    }
    installGcpQuotaAlerts(notificationChannel, monitoringConfig.alerting.alerts.gcpQuotas);
    installCloudSqlTxIdUtilizationAlert(notificationChannel);
    if (monitoringConfig.alerting.alerts.sequencerParticipantRegistration.enabled) {
      installSequencerParticipantRegistrationAlert(notificationChannel);
    }
    installNatAlerts(notificationChannel, monitoringConfig.alerting.alerts.natPortUsage);
    // the SV whose scan replicates to BigQuery, if any, which installs
    // the scheduled queries these alerts watch (common-sv bigQuery.ts)
    const bigQueryConfig = allSvsConfiguration.find(sv => sv.scanApp?.bigQuery)?.scanApp?.bigQuery;
    if (bigQueryConfig?.enableLegacyDatastream) {
      installLegacyBqMaxStalenessAlert(notificationChannel);
    }
    if (bigQueryConfig?.enableStagProdDatastream) {
      installBqAppendFailedAlert(notificationChannel, bigQueryConfig.retentionPeriodSeconds);
    }
    installBulkStorageCommittedDeletesAlert(notificationChannel);
  }
}
