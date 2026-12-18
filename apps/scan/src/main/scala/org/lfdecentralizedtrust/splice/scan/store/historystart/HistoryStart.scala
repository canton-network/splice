// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.scan.store.historystart

import com.digitalasset.canton.data.CantonTimestamp
import org.lfdecentralizedtrust.splice.scan.config.ScanStorageConfig

sealed trait HistoryStart {
  def firstOwnSegmentStart(storageConfig: ScanStorageConfig): CantonTimestamp
}

object HistoryStart {
  case object Genesis extends HistoryStart {
    override def firstOwnSegmentStart(storageConfig: ScanStorageConfig): CantonTimestamp =
      CantonTimestamp.MinValue
  }

  final case class From(recordTime: CantonTimestamp) extends HistoryStart {
    override def firstOwnSegmentStart(storageConfig: ScanStorageConfig): CantonTimestamp =
      storageConfig.computeBulkSnapshotTimeAfter(recordTime)
  }
}
