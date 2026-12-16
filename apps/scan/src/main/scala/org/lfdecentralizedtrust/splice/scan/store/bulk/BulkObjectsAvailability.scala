// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.scan.store.bulk

import com.digitalasset.canton.data.CantonTimestamp

sealed trait BulkObjectsAvailability

object BulkObjectsAvailability {
  case object Available extends BulkObjectsAvailability
  case object Processing extends BulkObjectsAvailability
  case object Backfilling extends BulkObjectsAvailability

  def of(
      progress: CantonTimestamp,
      requested: CantonTimestamp,
      firstOwnSegmentStart: Option[CantonTimestamp],
  ): BulkObjectsAvailability =
    if (progress >= requested) Available
    else if (firstOwnSegmentStart.exists(requested <= _)) Backfilling
    else Processing
}
