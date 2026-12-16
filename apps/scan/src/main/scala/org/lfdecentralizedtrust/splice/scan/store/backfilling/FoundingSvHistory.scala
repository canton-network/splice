// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.store.backfilling

import com.digitalasset.canton.config.NonNegativeFiniteDuration
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.topology.{PartyId, SynchronizerId}
import com.digitalasset.canton.tracing.TraceContext
import org.lfdecentralizedtrust.splice.scan.store.ScanHistoryBackfilling
import org.lfdecentralizedtrust.splice.store.{PageLimit, TreeUpdateWithMigrationId, UpdateHistory}

import scala.concurrent.{ExecutionContext, Future}

/** Where a store that is backfilled with the data from before it started ingesting reads that data from:
  * the update history of the Scan of the founding SV, if it starts with the founding transaction, or the
  * peer Scans. Shared by the stores that are backfilled this way, see [[choose]].
  */
object FoundingSvHistory {

  sealed trait HistoryStart extends Product with Serializable

  /** The update history has not ingested anything yet, so it is not known where it starts. */
  case object NotIngested extends HistoryStart

  /** The update history does not start with the founding transaction of the network, e.g., because the SV
    * joined later, because the participant was pruned before this Scan started ingesting, or because the
    * update history was pruned. A store that only reads the current migration id also treats a founding
    * transaction in an older migration id like this, see `UpdateHistoryVotesSource`.
    */
  case object NotFromGenesis extends HistoryStart

  /** The update history starts with the transaction that founded the network. It may still have gaps
    * after it, see [[historyStart]].
    *
    * @param migrationId the migration id of the founding transaction, which may be older than the current one
    * @param ingestedUpTo up to where it has ingested, if it has ingested anything since the app started
    */
  final case class FromGenesis(
      migrationId: Long,
      synchronizerId: SynchronizerId,
      foundingRecordTime: CantonTimestamp,
      ingestedUpTo: Option[CantonTimestamp],
  ) extends HistoryStart

  /** Where the update history starts.
    *
    * Note that this says nothing about gaps after the start: backfilling the update history from bulk
    * storage walks forward in time, so on a joining SV the update history may start with the founding
    * transaction and still miss later updates. Only on the founding SV does [[FromGenesis]] imply
    * that the update history is complete from there on, see [[choose]].
    *
    * The founding transaction is the first update that is visible to the DSO party: before it,
    * `SV1Initializer` only allocates parties, vets packages and changes the topology, none of which is
    * an update of the DSO party. So it is enough to look at the first update of the update history
    * (import updates aside, which only exist after a hard synchronizer migration). The update history is
    * ordered by migration id first, so that is in the lowest migration id it has. The founding transaction is
    * recognized by its content, so this does not need to know which migration id the network was founded in.
    */
  def historyStart(
      updateHistory: UpdateHistory,
      dsoParty: PartyId,
  )(implicit
      ec: ExecutionContext,
      tc: TraceContext,
  ): Future[HistoryStart] =
    if (!updateHistory.isReady) Future.successful(NotIngested)
    else
      updateHistory
        .getUpdatesWithoutImportUpdates(None, PageLimit.tryCreate(1))
        .map(first =>
          fromFirstUpdate(
            first.headOption,
            dsoParty,
            updateHistory.lastIngestedRecordTime,
          )
        )

  /** Where the update history starts, given its first update that is not an import update, see [[historyStart]]. */
  def fromFirstUpdate(
      first: Option[TreeUpdateWithMigrationId],
      dsoParty: PartyId,
      ingestedUpTo: Option[CantonTimestamp],
  ): HistoryStart =
    first match {
      case None => NotIngested
      case Some(first)
          if ScanHistoryBackfilling
            .isFoundingTransactionTreeUpdate(first.update, dsoParty.toProtoPrimitive) =>
        FromGenesis(
          first.migrationId,
          first.update.synchronizerId,
          first.update.update.recordTime,
          ingestedUpTo,
        )
      case Some(_) => NotFromGenesis
    }

  sealed trait BackfillingSource[+A] extends Product with Serializable
  case object FromPeers extends BackfillingSource[Nothing] {
    override def toString: String = "from peers"
  }
  final case class FromLocalHistory[+A](history: A) extends BackfillingSource[A] {
    override def toString: String = "from the update history"
  }

  sealed trait SourceChoice[+A] extends Product with Serializable
  final case class WaitFor(reason: String) extends SourceChoice[Nothing]
  final case class Use[+A](source: BackfillingSource[A], reason: String) extends SourceChoice[A]

  /** Chooses where to read the data before `firstIngested` from.
    *
    * The update history of this Scan is only used on the founding SV: its Scan ingests from the founding
    * transaction on, and never copies update history from elsewhere, so an update history that starts with
    * the founding transaction has every update between that and `firstIngested`.
    * The update history of any other Scan may start with the founding transaction as well, but be
    * incomplete after it, e.g., while it is being loaded from bulk storage.
    *
    * Even on the founding SV, the update history is not used if
    * - it does not start with the founding transaction in the current migration id (see
    *   [[NotFromGenesis]]), e.g., after a hard synchronizer migration, or once it is pruned, or
    * - the founding transaction is more than `maxLocalHistory` before `firstIngested`.
    *
    * @param isFoundingSv whether this is the Scan of the SV that founded the network
    * @param localHistoryStart where the update history of this Scan starts
    * @param store the store that is backfilled, for the reasons
    */
  def choose(
      isFoundingSv: Boolean,
      localHistoryStart: HistoryStart,
      firstIngested: CantonTimestamp,
      maxLocalHistory: NonNegativeFiniteDuration,
      store: String,
  ): SourceChoice[FromGenesis] =
    localHistoryStart match {
      case _ if !isFoundingSv =>
        Use(FromPeers, "this is not the Scan of the founding SV")
      case NotIngested =>
        WaitFor("The update history has not ingested anything yet")
      case NotFromGenesis =>
        Use(
          FromPeers,
          "the update history does not start with the founding transaction of the network, " +
            "or not in a migration id that this store can read",
        )
      case start: FromGenesis =>
        val localHistory =
          java.time.Duration.between(start.foundingRecordTime.toInstant, firstIngested.toInstant)
        if (localHistory.compareTo(maxLocalHistory.asJava) > 0)
          Use(
            FromPeers,
            s"the update history starts with the founding transaction at ${start.foundingRecordTime}, " +
              s"but that is more than $maxLocalHistory before $store started ingesting at $firstIngested, " +
              "which is too much update history to read",
          )
        // The update history starts with the founding transaction (see FromGenesis). It must also have ingested
        // up to where the store started ingesting, so that no update is missing between the two.
        else if (start.ingestedUpTo.exists(_ >= firstIngested))
          Use(
            FromLocalHistory(start),
            s"the update history starts with the founding transaction at ${start.foundingRecordTime}, " +
              s"and has ingested up to where $store started ingesting at $firstIngested",
          )
        else
          WaitFor(
            s"The update history has not ingested up to $firstIngested yet (${start.ingestedUpTo})"
          )
    }
}
