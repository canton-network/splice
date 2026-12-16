// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.store.bulk

import io.grpc.Status
import org.lfdecentralizedtrust.splice.scan.config.BulkStorageConfig
import org.lfdecentralizedtrust.splice.scan.store.historystart.HistoryStart

import scala.concurrent.{ExecutionContext, Future}

/** `debugForceStartFromGenesis` writes bulk storage again from the update
  * history in this Scan's database, so it only works when that database holds
  * the update history from genesis. The update history before the start of a
  * limited analyzable time window may be pruned, and the load from bulk
  * storage deletes it, so the flag needs an unlimited window.
  */
object ForceStartFromGenesis {

  def refusal(
      historyStart: Option[HistoryStart],
      analyzableTimeWindowIsUnlimited: Boolean,
  ): Option[String] =
    historyStart match {
      case None => Some("the history start of this Scan is not known yet")
      case Some(HistoryStart.From(recordTime)) =>
        Some(s"the update history of this Scan starts at $recordTime, not at genesis")
      case Some(HistoryStart.Genesis) if !analyzableTimeWindowIsUnlimited =>
        Some(
          "the analyzable time window is limited, so the update history before its start may be pruned"
        )
      case Some(HistoryStart.Genesis) => None
    }

  def failIfRefused(
      config: BulkStorageConfig,
      historyStart: () => Future[Option[HistoryStart]],
      analyzableTimeWindowIsUnlimited: Boolean,
  )(implicit ec: ExecutionContext): Future[Unit] =
    if (!config.debugForceStartFromGenesis) Future.unit
    else
      historyStart().map { start =>
        refusal(start, analyzableTimeWindowIsUnlimited).foreach { reason =>
          throw Status.FAILED_PRECONDITION
            .withDescription(
              s"debugForceStartFromGenesis is set, but $reason. " +
                "It only works on a Scan that holds its update history from genesis: unset it."
            )
            .asRuntimeException()
        }
      }
}
