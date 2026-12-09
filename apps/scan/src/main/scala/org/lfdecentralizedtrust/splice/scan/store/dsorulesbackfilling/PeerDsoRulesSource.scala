// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.store.dsorulesbackfilling

import com.digitalasset.canton.tracing.TraceContext
import org.lfdecentralizedtrust.splice.scan.store.db.DbDsoRulesStore.{
  DsoRulesBackfillCursor,
  HistoricalDsoRules,
}
import org.lfdecentralizedtrust.splice.scan.util.PeerBftScanConnection

import scala.concurrent.{ExecutionContext, Future}

/** Where [[DsoRulesStoreBackfilling]] reads the DsoRules from if the update history of this Scan is not complete:
  * the peer Scans.
  */
trait PeerDsoRulesSource {

  /** A page of at most `count` DsoRules strictly before `cursor`, newest first.
    * Empty if there is nothing before the cursor. Fails if the peers cannot serve the page yet.
    */
  def dsoRulesBefore(cursor: DsoRulesBackfillCursor, count: Int)(implicit
      tc: TraceContext
  ): Future[Seq[HistoricalDsoRules]]
}

/** Reads from the peer Scans of this SV, with BFT agreement between them. */
class BftPeerDsoRulesSource(peerConnection: PeerBftScanConnection)(implicit ec: ExecutionContext)
    extends PeerDsoRulesSource
    with AutoCloseable {

  override def dsoRulesBefore(cursor: DsoRulesBackfillCursor, count: Int)(implicit
      tc: TraceContext
  ): Future[Seq[HistoricalDsoRules]] =
    peerConnection.connection.flatMap(_.getDsoRulesBefore(cursor, count))

  override def close(): Unit = peerConnection.close()
}
