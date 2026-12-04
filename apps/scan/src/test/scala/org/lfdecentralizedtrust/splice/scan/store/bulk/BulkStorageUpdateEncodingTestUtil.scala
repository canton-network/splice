// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.store
package bulk

import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.logging.ErrorLoggingContext
import io.circe.syntax.*
import org.lfdecentralizedtrust.splice.http.v0.definitions.UpdateHistoryItemV2
import org.lfdecentralizedtrust.splice.scan.admin.http.{
  ProtobufJsonScanHttpEncodings,
  ScanHttpEncodings,
  ScanJsonSupport,
}
import org.lfdecentralizedtrust.splice.scan.config.ScanStorageConfig
import org.lfdecentralizedtrust.splice.store.TreeUpdateWithMigrationId

import java.time.Instant

/** The update encoding of bulk storage, for tests. */
object BulkStorageUpdateEncodingTestUtil {

  /** The record time the test updates are placed relative to. */
  val baseRecordTime: CantonTimestamp =
    CantonTimestamp.assertFromInstant(Instant.parse("2026-01-01T00:00:00Z"))

  /** The line [[UpdateHistorySegmentBulkStorage]] writes for an update, in the
    * lossless encoding.
    */
  def encode(update: TreeUpdateWithMigrationId)(implicit elc: ErrorLoggingContext): String = {
    import ScanJsonSupport.*
    ScanHttpEncodings
      .encodeUpdateV2(
        update,
        ScanStorageConfig.Encoding.ProtobufJson.damlValueEncoding,
        ScanHttpEncodings.V1,
      )
      .asJson
      .noSpacesSortKeys
  }

  /** What bulk storage gives back for an update: its line, decoded. */
  def roundTripped(update: TreeUpdateWithMigrationId)(implicit
      elc: ErrorLoggingContext
  ): TreeUpdateWithMigrationId =
    ProtobufJsonScanHttpEncodings.httpToLapiUpdate(
      io.circe.parser.decode[UpdateHistoryItemV2](encode(update)).fold(err => throw err, identity)
    )
}
