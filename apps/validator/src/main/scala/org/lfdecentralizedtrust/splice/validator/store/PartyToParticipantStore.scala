// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.validator.store

import com.digitalasset.canton.topology.{ParticipantId, PartyId}
import com.digitalasset.canton.tracing.TraceContext
import org.lfdecentralizedtrust.splice.environment.ledger.api.TopologyTransactionUpdate

import scala.concurrent.Future

trait PartyToParticipantStore {

  def lastIngestedOffset()(implicit tc: TraceContext): Future[Option[Long]]

  def initialize(offset: Long, hostingParticipants: Map[PartyId, Seq[ParticipantId]])(implicit
      tc: TraceContext
  ): Future[Unit]

  def ingest(updates: Seq[TopologyTransactionUpdate])(implicit tc: TraceContext): Future[Unit]

  def topologyStats()(implicit tc: TraceContext): Future[PartyToParticipantStore.TopologyStats]
}

object PartyToParticipantStore {

  /** @param numParties the number of parties in the topology state, including parties without hosting participants
    * @param numPartiesPerParticipant the number of parties hosted by each participant that hosts at least one party
    */
  final case class TopologyStats(
      numParties: Long,
      numPartiesPerParticipant: Map[ParticipantId, Long],
  )
}
