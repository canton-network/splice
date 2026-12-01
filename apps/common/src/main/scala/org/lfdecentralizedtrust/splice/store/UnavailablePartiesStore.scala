// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.store

import com.digitalasset.canton.topology.PartyId
import com.digitalasset.canton.tracing.TraceContext

import scala.concurrent.{ExecutionContext, Future}

trait UnavailablePartiesStore {

  // Adds or updates parties as of now
  def addParties(parties: Seq[PartyId])(implicit tc: TraceContext): Future[Set[PartyId]] =
    addParties(parties).map(_.toIgnore)(ExecutionContext.parasitic)

  // Like addParties, also returning how many parties were actually added or had their backoff extended
  def addParties(parties: Seq[PartyId])(implicit
      tc: TraceContext
  ): Future[UnavailablePartiesStore.Added]

  // Removes specific parties from the store, returning the parties that were actually removed
  def removeParties(parties: Seq[PartyId])(implicit tc: TraceContext): Future[Seq[PartyId]]

  // Lists parties that are being ignored as of now
  def listParties()(implicit tc: TraceContext): Future[Seq[PartyId]]

}

object UnavailablePartiesStore {

  final case class Added(toIgnore: Set[PartyId], affected: Int)

  def listParties(
      store: Option[UnavailablePartiesStore]
  )(implicit tc: TraceContext): Future[Set[PartyId]] =
    store.fold(Future.successful(Set.empty[PartyId]))(
      _.listParties().map(_.toSet)(ExecutionContext.parasitic)
    )
}
