// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.config

import com.digitalasset.canton.config.NonNegativeFiniteDuration

final case class PeriodicBackupDumpConfig(
    location: BackupDumpConfig,
    backupInterval: NonNegativeFiniteDuration,
)
