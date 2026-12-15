// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.syncoperator

import com.digitalasset.base.error.utils.ErrorDetails
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.sequencing.protocol.TrafficState
import com.digitalasset.canton.sequencing.traffic.TrafficControlErrors
import com.digitalasset.canton.synchronizer.sequencer.traffic.TimestampSelector
import com.digitalasset.canton.topology.{Member, SynchronizerId}
import com.digitalasset.canton.tracing.TraceContext
import io.grpc.StatusRuntimeException
import org.lfdecentralizedtrust.splice.environment.SequencerAdminConnection
import org.lfdecentralizedtrust.splice.http.v0.definitions.TrafficReportInterval
import org.lfdecentralizedtrust.splice.syncoperator.TrafficReportReader.{
  UpgradeTimes,
  cannotProvide,
  notOver,
}

import java.time.ZoneOffset
import scala.concurrent.{ExecutionContext, Future}

/** Reads every participant's cumulative consumed traffic from the sequencer's traffic journal just
  * before both ends of each interval of the traffic report.
  * ReconcileDedicatedSynchronizerParametersTrigger keeps the base rate at zero, so extra traffic is
  * all of it, the difference is exactly what the interval charged, and it is the same on every
  * sequencer.
  *
  * Across a logical synchronizer upgrade, readings up to the upgrade time come from the current
  * sequencer and later ones from the successor. A successor takes over each member's counter at
  * the upgrade but not the history before it.
  */
class TrafficReportReader(
    report: TrafficReport,
    synchronizerId: SynchronizerId,
    current: SequencerAdminConnection,
    successor: Option[SequencerAdminConnection],
)(implicit ec: ExecutionContext) {

  /** Reports the intervals that start at `starts`, which are consecutive, or says why the sequencer
    * can't serve all of them.
    */
  def read(
      starts: Seq[CantonTimestamp]
  )(implicit tc: TraceContext): Future[Either[String, Seq[TrafficReportInterval]]] =
    for {
      upgrades <- upgradeTimes()
      before <- unreadable(upgrades, starts)
      intervals <- before.fold(readIntervals(upgrades, starts.toList))(error =>
        Future.successful(Left(error))
      )
      // Canton prunes the journal before it moves the bound, so check the bound again in case a
      // prune ran during the read. A prune that hasn't moved the bound yet can't be seen here, so
      // the sequencer must not be pruned while a report is read.
      after <- if (intervals.isRight) unreadable(upgrades, starts) else Future.successful(None)
    } yield after.fold(intervals)(Left(_))

  /** Why the sequencers can't serve `starts`: one of them pruned the first reading it serves, or
    * that reading predates the upgrade to the current sequencer.
    */
  private def unreadable(upgrades: UpgradeTimes, starts: Seq[CantonTimestamp])(implicit
      tc: TraceContext
  ): Future[Option[String]] = {
    val readings = starts ++ starts.lastOption.map(_.plus(report.intervalLength))
    val (fromSuccessor, fromCurrent) = readings.partition(successorAt(upgrades, _).isDefined)
    val checks =
      fromCurrent.headOption.map(unreadableAt(current, upgrades.currentFrom, _)).toList ++
        successor.zip(fromSuccessor.headOption).map { case (successorConnection, first) =>
          unreadableAt(successorConnection, None, first)
        }
    Future.sequence(checks).map(_.flatten.headOption)
  }

  /** Why `sequencer` can't serve a reading at `first`: it pruned it, or it predates `from`, the
    * upgrade to that sequencer.
    */
  private def unreadableAt(
      sequencer: SequencerAdminConnection,
      from: Option[CantonTimestamp],
      first: CantonTimestamp,
  )(implicit tc: TraceContext): Future[Option[String]] =
    sequencer.getSequencerPruningStatus().map { pruningStatus =>
      // The sequencer refuses readings at or before its pruning lower bound, and before the
      // upgrade to it. A start is read a microsecond before it, so the start must come after the
      // microsecond that follows the lower bound, and after the upgrade.
      val afterPruned = pruningStatus.lowerBound.immediateSuccessor
      val bound = from.fold(afterPruned)(_.max(afterPruned))
      Option.when(first <= bound)(cannotProvide(report.firstReadableStart(bound)))
    }

  /** The successor, for a reading after the upgrade to it. Other readings come from the current
    * sequencer.
    */
  private def successorAt(
      upgrades: UpgradeTimes,
      time: CantonTimestamp,
  ): Option[SequencerAdminConnection] =
    successor.filter(_ => upgrades.successorFrom.exists(time > _))

  private def readIntervals(
      upgrades: UpgradeTimes,
      starts: List[CantonTimestamp],
  )(implicit tc: TraceContext): Future[Either[String, Seq[TrafficReportInterval]]] =
    starts.headOption
      .fold(Future.successful[Either[String, List[Long]]](Right(Nil)))(first =>
        readTrafficStates(upgrades, first).flatMap {
          case None => Future.successful(Left(notOver(first, first.plus(report.intervalLength))))
          case Some(atFirst) => readConsumed(upgrades, starts, atFirst)
        }
      )
      .map(
        _.map(consumed =>
          starts.zip(consumed).map { case (start, trafficConsumed) =>
            interval(start, trafficConsumed)
          }
        )
      )

  /** The traffic consumed in each interval that starts at `starts`, or why the sequencer can't
    * serve the first one it fails on.
    */
  private def readConsumed(
      upgrades: UpgradeTimes,
      starts: List[CantonTimestamp],
      atStart: Map[Member, TrafficState],
  )(implicit tc: TraceContext): Future[Either[String, List[Long]]] =
    starts match {
      case Nil => Future.successful(Right(Nil))
      case start :: rest =>
        val end = start.plus(report.intervalLength)
        readTrafficStates(upgrades, end).flatMap {
          case None => Future.successful(Left(notOver(start, end)))
          case Some(atEnd) =>
            readConsumed(upgrades, rest, atEnd)
              .map(_.map(TrafficReport.participantsConsumed(atStart, atEnd) :: _))
        }
    }

  /** The current sequencer's topology still lists the upgrade that made it current. */
  private def upgradeTimes()(implicit tc: TraceContext): Future[UpgradeTimes] =
    for {
      psid <- current.getPhysicalSynchronizerId()
      announcements <- current.listLsuAnnouncements(synchronizerId)
    } yield {
      val upgrades = announcements.map(_.mapping)
      UpgradeTimes(
        currentFrom =
          upgrades.find(_.successorSynchronizerId.serial == psid.serial).map(_.upgradeTime),
        successorFrom =
          upgrades.find(_.successorSynchronizerId.serial > psid.serial).map(_.upgradeTime),
      )
    }

  /** Every member's traffic state from just before `time`, or None while the sequencer has not
    * sequenced past `time` yet. A reading includes the traffic consumed at its timestamp, so the
    * report reads a microsecond earlier to count that traffic in the interval that starts at
    * `time`. Members that left are still read, with their traffic from when they left.
    */
  private def readTrafficStates(upgrades: UpgradeTimes, time: CantonTimestamp)(implicit
      tc: TraceContext
  ): Future[Option[Map[Member, TrafficState]]] =
    successorAt(upgrades, time)
      .getOrElse(current)
      .listSequencerTrafficControlState(
        timestampSelector = TimestampSelector.ExactTimestamp(time.immediatePredecessor)
      )
      .map(states => Some(states.map(state => state.member -> state.state).toMap))
      .recover {
        // A successor that has not taken over the counters yet has not sequenced anything either.
        case e: StatusRuntimeException
            if ErrorDetails.matches(e, TrafficControlErrors.RequestedTimestampInTheFuture) ||
              ErrorDetails.matches(e, TrafficControlErrors.LsuTrafficNotInitialized) =>
          None
      }

  private def interval(start: CantonTimestamp, trafficConsumed: Long) =
    TrafficReportInterval(
      startRecordTime = start.toInstant.atOffset(ZoneOffset.UTC),
      endRecordTime = start.plus(report.intervalLength).toInstant.atOffset(ZoneOffset.UTC),
      trafficConsumed = trafficConsumed,
    )
}

object TrafficReportReader {
  def cannotProvide(firstReadable: CantonTimestamp): String =
    s"The sequencer pruned the intervals before $firstReadable, or they predate the upgrade to " +
      s"it. Request a range that starts at or after $firstReadable."

  def notOver(start: CantonTimestamp, end: CantonTimestamp): String =
    s"The interval [$start, $end) is not over yet, or the sequencer has not sequenced past its " +
      s"end. Request a range that ends at or before $start (or wait for long enough after " +
      s"$end and retry)."

  private final case class UpgradeTimes(
      currentFrom: Option[CantonTimestamp],
      successorFrom: Option[CantonTimestamp],
  )
}
