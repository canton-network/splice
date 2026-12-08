// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.validator.domain

import cats.syntax.traverse.*
import com.digitalasset.nonempty.NonEmpty
import com.digitalasset.canton.admin.api.client.data.SequencerConnectionPoolDelaysAccess.*
import com.digitalasset.canton.admin.api.client.data.SubscriptionLivenessLimitsAccess.*
import com.digitalasset.canton.{SequencerAlias, SynchronizerAlias}
import com.digitalasset.canton.config.RequireTypes.{NonNegativeInt, PositiveInt}
import com.digitalasset.canton.config.SynchronizerTimeTrackerConfig
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.logging.{NamedLoggerFactory, NamedLogging}
import com.digitalasset.canton.participant.admin.data.LsuForceFlag
import com.digitalasset.canton.participant.synchronizer.SynchronizerConnectionConfig
import com.digitalasset.canton.sequencing.{
  GrpcSequencerConnection,
  SequencerConnectionPenaltyConfig,
  SequencerConnectionPoolDelays,
  SequencerConnections,
  SubmissionRequestAmplification,
  SubscriptionLivenessLimits,
}
import com.digitalasset.canton.time.{Clock, NonNegativeFiniteDuration}
import com.digitalasset.canton.topology.PhysicalSynchronizerId
import com.digitalasset.canton.tracing.TraceContext
import com.digitalasset.canton.util.MonadUtil
import io.grpc.Status
import org.lfdecentralizedtrust.splice.config.Thresholds
import org.lfdecentralizedtrust.splice.environment.{
  ParticipantAdminConnection,
  RetryFor,
  RetryProvider,
}
import org.lfdecentralizedtrust.splice.scan.admin.api.client.BftScanConnection
import org.lfdecentralizedtrust.splice.scan.admin.api.client.commands.HttpScanAppClient.DsoSequencer
import org.lfdecentralizedtrust.splice.validator.config.{
  ValidatorAppBackendConfig,
  ValidatorRollForwardLsuConfig,
}

import scala.concurrent.{ExecutionContext, Future}

class SynchronizerConnector(
    config: ValidatorAppBackendConfig,
    participantAdminConnection: ParticipantAdminConnection,
    scanConnection: BftScanConnection,
    retryProvider: RetryProvider,
    val loggerFactory: NamedLoggerFactory,
)(implicit ec: ExecutionContext)
    extends NamedLogging {

  def waitForDecentralizedSynchronizerIsRegisteredAndConnected()(implicit
      tc: TraceContext
  ): Future[Unit] = {
    retryProvider.waitUntil(
      RetryFor.WaitingOnInitDependency,
      "ensure_decentralized_synchronizer_registered",
      "decentralized synchronizer is already registered",
      participantAdminConnection
        .isSynchronizerRegistered(config.domains.global.alias)
        .flatMap {
          case true =>
            participantAdminConnection
              .listConnectedSynchronizers()
              .map(
                _.find(_.synchronizerAlias == config.domains.global.alias).fold(
                  throw Status.FAILED_PRECONDITION
                    .withDescription("Global Synchronizer not connected in the participant")
                    .asRuntimeException()
                )(_ => ())
              )
          case false =>
            throw Status.NOT_FOUND
              .withDescription("Global Synchronizer not registered in the participant")
              .asRuntimeException()
        },
      logger,
    )
  }

  def ensureDecentralizedSynchronizerRegisteredAndConnectedWithCurrentConfig(clock: Clock)(implicit
      tc: TraceContext
  ): Future[Unit] = {
    getDecentralizedSynchronizerConfigs(clock).flatMap(config => ensureDomainRegistered(config))
  }

  private def getDecentralizedSynchronizerConfigs(clock: Clock)(implicit
      tc: TraceContext
  ): Future[SynchronizerConnectionConfig] = {
    val alias = config.domains.global.alias
    config.domains.global.url match {
      case None =>
        psidForSync(alias)
          .flatMap {
            case Some(psid) => Future.successful(psid.serial)
            case None =>
              logger.info("No registered physical synchronizer id, using active id from scan")
              retryProvider
                .getValueWithRetries(
                  RetryFor.Automation,
                  "scan_physical_synchronizer_id",
                  "physical synchronizer id from scan",
                  scanConnection
                    .getActivePhysicalSynchronizerSerial(),
                  logger,
                )
          }
          .flatMap(waitForSequencerConnectionsFromScan(clock, _))
          .flatMap(buildSynchronizerConfig(alias, _))
      case Some(url) =>
        buildSynchronizerConfig(
          alias,
          SequencerConnections
            .tryMany(
              connections = Seq(
                GrpcSequencerConnection
                  .create(url)
                  .fold(
                    error =>
                      throw Status.INVALID_ARGUMENT
                        .withDescription(s"Invalid synchronizer url $url: $error")
                        .asRuntimeException(),
                    identity,
                  )
              ),
              sequencerTrustThreshold = PositiveInt.one,
              sequencerLivenessMargin = NonNegativeInt.zero,
              submissionRequestAmplification = SubmissionRequestAmplification(
                PositiveInt.one,
                config.sequencerRequestAmplificationPatience.toInternal,
              ),
              sequencerConnectionPoolDelays = config.sequencerConnectionPoolDelays.toInternal,
              subscriptionLivenessLimits = config.subscriptionLivenessLimits.toInternal,
              sequencerConnectionPenaltyConfig = SequencerConnectionPenaltyConfig.default,
            ),
        )
    }
  }

  private def psidForSync(alias: SynchronizerAlias)(implicit
      tc: TraceContext
  ): Future[Option[PhysicalSynchronizerId]] =
    retryProvider.getValueWithRetries(
      RetryFor.WaitingOnInitDependency,
      "participant_physical_synchronizer_id",
      s"physical synchronizer id for $alias",
      participantAdminConnection.lookupPhysicalSynchronizerId(alias),
      logger,
    )

  def ensureExtraSynchronizersRegisteredOrManualLsu()(implicit tc: TraceContext): Future[Unit] =
    MonadUtil.sequentialTraverse_(config.domains.extra) { synchronizer =>
      val sequencerConnections = SynchronizerConnector
        .extraSequencerConnections(
          synchronizer.sequencerUrls,
          synchronizer.sequencers.flatMap(_.threshold),
          config.sequencerRequestAmplificationPatience.toInternal,
          config.sequencerConnectionPoolDelays.toInternal,
          config.subscriptionLivenessLimits.toInternal,
        )
        .fold(
          error =>
            throw Status.INVALID_ARGUMENT
              .withDescription(
                s"Invalid synchronizer url for synchronizer $synchronizer: $error"
              )
              .asRuntimeException(),
          identity,
        )
      synchronizer.rollForwardLsu match {
        case Some(rollForward) =>
          rollForwardOrRegisterExtraSynchronizer(
            synchronizer.alias,
            sequencerConnections,
            rollForward,
          )
        case None =>
          ensureExtraSynchronizerRegistered(synchronizer.alias, sequencerConnections)
      }
    }

  private def ensureExtraSynchronizerRegistered(
      alias: SynchronizerAlias,
      sequencerConnections: SequencerConnections,
  )(implicit tc: TraceContext): Future[Unit] =
    buildSynchronizerConfig(alias, sequencerConnections).flatMap(ensureDomainRegistered)

  /** Moves the participant to the nodes an extra synchronizer was rolled forward to, with a manual
    * LSU, if it is still on an earlier serial. Applies the configured sequencers if it is on the
    * roll-forward's serial or not registered yet, and fails if it is on a later serial.
    */
  private def rollForwardOrRegisterExtraSynchronizer(
      alias: SynchronizerAlias,
      newSequencerConnections: SequencerConnections,
      rollForward: ValidatorRollForwardLsuConfig,
  )(implicit tc: TraceContext): Future[Unit] =
    participantAdminConnection.lookupRegisteredSynchronizer(alias).flatMap {
      _.flatMap(_.psid.toOption) match {
        case Some(currentPsid) if currentPsid.serial < rollForward.newPhysicalSynchronizerSerial =>
          val successorPsid = PhysicalSynchronizerId(
            currentPsid.logical,
            rollForward.newPhysicalSynchronizerSerial,
            rollForward.newPhysicalSynchronizerProtocolVersion,
          )
          for {
            upgradeTime <- participantAdminConnection
              .listLsuAnnouncements(currentPsid.logical)
              .map {
                case Seq(announcement) => announcement.mapping.upgradeTime
                case announcements =>
                  throw Status.FAILED_PRECONDITION
                    .withDescription(
                      s"Expected exactly one LSU announcement on $currentPsid but got $announcements"
                    )
                    .asRuntimeException()
              }
            _ = logger.info(
              s"Participant is on physical synchronizer id $currentPsid, initiating manual LSU to $successorPsid"
            )
            // The configured sequencers replace the ones of the current connection.
            _ <- participantAdminConnection.performManualLsu(
              currentPsid,
              successorPsid,
              Some(upgradeTime),
              synchronizerConfig(alias, Some(successorPsid), newSequencerConnections),
              // A roll-forward replaces a failed LSU, so it can skip the serial of the failed successor.
              // The serial comes from the roll-forward config, which the synchronizer's operators agree on.
              forceFlags = Set(LsuForceFlag.AllowNonConsecutiveSerial),
            )
          } yield logger.info("Manual LSU completed")
        case Some(currentPsid) if currentPsid.serial > rollForward.newPhysicalSynchronizerSerial =>
          throw Status.FAILED_PRECONDITION
            .withDescription(
              s"Participant is on physical synchronizer id $currentPsid, which is past serial ${rollForward.newPhysicalSynchronizerSerial} of the roll-forward-lsu config for $alias"
            )
            .asRuntimeException()
        case _ => ensureExtraSynchronizerRegistered(alias, newSequencerConnections)
      }
    }

  private def ensureDomainRegistered(
      syncConfig: SynchronizerConnectionConfig
  )(implicit tc: TraceContext): Future[Unit] = {
    logger.info(
      s"Ensuring domain ${syncConfig.synchronizerAlias} registered with config $syncConfig"
    )
    participantAdminConnection.ensureSynchronizerRegisteredAndConnected(
      syncConfig,
      overwriteExistingConnection = true,
      reconnectOnSynchronizerConfigurationChange =
        config.parameters.enabledFeatures.reconnectOnSynchronizerConfigurationChange,
      retryFor = RetryFor.WaitingOnInitDependency,
    )
  }

  private def buildSynchronizerConfig(
      alias: SynchronizerAlias,
      sequencerConnections: SequencerConnections,
  )(implicit tc: TraceContext): Future[SynchronizerConnectionConfig] =
    psidForSync(alias).map(synchronizerConfig(alias, _, sequencerConnections))

  private def synchronizerConfig(
      alias: SynchronizerAlias,
      psid: Option[PhysicalSynchronizerId],
      sequencerConnections: SequencerConnections,
  ): SynchronizerConnectionConfig =
    SynchronizerConnectionConfig(
      alias,
      sequencerConnections,
      psid = psid,
      timeTracker = SynchronizerTimeTrackerConfig(
        minObservationDuration = config.timeTrackerMinObservationDuration,
        observationLatency = config.timeTrackerObservationLatency,
      ),
    )

  private def waitForSequencerConnectionsFromScan(clock: Clock, synchronizerSerial: NonNegativeInt)(
      implicit tc: TraceContext
  ): Future[SequencerConnections] = {
    retryProvider.getValueWithRetries(
      // Short retries since usually a failure here is just a misconfiguration error.
      // The only case where this can happen is during a domain migration and even then
      // it is fairly unlikely outside of tests for validators to come up fast enough that
      // scan has not yet updated.
      RetryFor.WaitingOnInitDependency, // because the scan connections might still be in bootstrap phase
      "scan_sequencer_connections",
      "non-empty sequencer connections from scan",
      getSequencerConnectionsFromScan(Right(clock), synchronizerSerial)
        .map { case (_, connections, time) =>
          if (connections.isEmpty) {
            throw Status.NOT_FOUND
              .withDescription(
                s"sequencer connections for serial $synchronizerSerial is empty at $time"
              )
              .asRuntimeException()
          } else {
            NonEmpty.from(connections) match {
              case None =>
                throw Status.NOT_FOUND
                  .withDescription(
                    s"sequencer connections for serial $synchronizerSerial is empty at $time"
                  )
                  .asRuntimeException()
              case Some(nonEmptyConnections) =>
                val threshold: PositiveInt =
                  config.domains.global.trustedSynchronizerConfig match {
                    case Some(config) => PositiveInt.tryCreate(config.threshold)
                    case None =>
                      Thresholds.sequencerConnectionsSizeThreshold(nonEmptyConnections.size)
                  }

                // max(threshold, sequencerConnectionsSizeThreshold) is used to ensure that even in small configurations
                // (e.g., N=3, f+1=1) we have enough retries to make sure that the request is eventually processed by a live sequencer.

                val amplificationFactor = PositiveInt.tryCreate(
                  Math.max(
                    threshold.unwrap,
                    Thresholds
                      .sequencerSubmissionRequestAmplification(nonEmptyConnections.size)
                      .unwrap,
                  )
                )

                SequencerConnections.tryMany(
                  nonEmptyConnections.forgetNE,
                  threshold,
                  submissionRequestAmplification = SubmissionRequestAmplification(
                    amplificationFactor,
                    config.sequencerRequestAmplificationPatience.toInternal,
                  ),
                  sequencerLivenessMargin =
                    Thresholds.sequencerConnectionsLivenessMargin(nonEmptyConnections.size),
                  sequencerConnectionPoolDelays = config.sequencerConnectionPoolDelays.toInternal,
                  subscriptionLivenessLimits = config.subscriptionLivenessLimits.toInternal,
                  sequencerConnectionPenaltyConfig = SequencerConnectionPenaltyConfig.default,
                )
            }
          }
        },
      logger,
    )
  }

  def getSequencerConnectionsFromScan(
      timeOrClock: Either[CantonTimestamp, Clock],
      synchronizerSerial: NonNegativeInt,
  )(implicit
      traceContext: TraceContext
  ): Future[(SynchronizerAlias, Seq[GrpcSequencerConnection], CantonTimestamp)] = {
    val domainTime = timeOrClock match {
      case Left(time) => time
      case Right(clock) => clock.now
    }
    for {
      domainSequencers <- scanConnection.listDsoSequencers()
      decentralizedSynchronizerId <- scanConnection.getAmuletRulesDomain()(traceContext)
    } yield {
      (
        config.domains.global.alias,
        domainSequencers
          .filter(sequencers =>
            // This filter should be a noop since we only ever expect to have one synchronizer here
            // so this is just an extra safeguard.
            sequencers.synchronizerId == decentralizedSynchronizerId
          )
          .flatMap { sequencers =>
            val serialSequencers =
              sequencers.sequencers
                .filter(_.serial == synchronizerSerial.unwrap.toLong)
            val svFilteredSequencers = config.domains.global.trustedSynchronizerConfig match {
              case Some(config) =>
                val allowedNamesSet = config.svNames.toList.toSet
                logger.debug(
                  s"Filtering sequencers to only include: ${allowedNamesSet.toList.mkString(", ")}"
                )
                serialSequencers.filter(s => allowedNamesSet.contains(s.svName))
              case None =>
                serialSequencers
            }
            val validConnections = SynchronizerConnector.extractValidConnections(
              svFilteredSequencers,
              domainTime,
            )
            val sequencerIdsPublishedBySeveralSvs = validConnections
              .groupBy(_.sequencerId)
              .collect {
                case (Some(sequencerId), connections) if connections.sizeIs > 1 => sequencerId
              }
            if (sequencerIdsPublishedBySeveralSvs.nonEmpty) {
              logger.warn(
                s"Sequencer ids $sequencerIdsPublishedBySeveralSvs are published by several SVs, connecting to each published url with the published id as expected sequencer id"
              )
            }
            logger.debug(
              s"For synchronizer ${config.domains.global.alias} at time $domainTime using $validConnections from scan"
            )
            validConnections
          },
        domainTime,
      )
    }
  }

}

object SynchronizerConnector {

  /** The connections to the sequencers of an extra synchronizer. A single sequencer is connected to
    * as before. Several of them get the configured threshold, or else the one used for the global
    * synchronizer, and are named after their urls as aliases must be unique.
    */
  private[domain] def extraSequencerConnections(
      urls: Seq[String],
      configuredThreshold: Option[PositiveInt],
      amplificationPatience: NonNegativeFiniteDuration,
      connectionPoolDelays: SequencerConnectionPoolDelays,
      subscriptionLivenessLimits: SubscriptionLivenessLimits,
  ): Either[String, SequencerConnections] =
    urls match {
      case Seq(url) => GrpcSequencerConnection.create(url).map(SequencerConnections.single)
      case _ =>
        for {
          connections <- urls.traverse(url =>
            SequencerAlias
              .create(url)
              .flatMap(alias => GrpcSequencerConnection.create(url, sequencerAlias = alias))
          )
          nonEmptyConnections <- NonEmpty.from(connections).toRight("no sequencer url is set")
          threshold = configuredThreshold.getOrElse(
            Thresholds.sequencerConnectionsSizeThreshold(urls.size)
          )
          sequencerConnections <- SequencerConnections.many(
            nonEmptyConnections,
            threshold,
            Thresholds.sequencerConnectionsLivenessMargin(urls.size),
            // As for the global synchronizer, the amplification is at least the threshold.
            SubmissionRequestAmplification(
              PositiveInt.tryCreate(
                Math.max(
                  threshold.unwrap,
                  Thresholds.sequencerSubmissionRequestAmplification(urls.size).unwrap,
                )
              ),
              amplificationPatience,
            ),
            connectionPoolDelays,
            subscriptionLivenessLimits,
            SequencerConnectionPenaltyConfig.default,
          )
        } yield sequencerConnections
    }

  private[domain] def extractValidConnections(
      sequencers: Seq[DsoSequencer],
      domainTime: CantonTimestamp,
  ): Seq[GrpcSequencerConnection] = {
    // sequencers are ignored if they have an empty url or are not yet available (`before availableAfter`)
    val availableSequencers = sequencers
      .filter(sequencer =>
        sequencer.url.nonEmpty && !domainTime.toInstant.isBefore(sequencer.availableAfter)
      )
      .distinctBy(sequencer => (sequencer.id, sequencer.url))
    val publishersPerSequencerId =
      availableSequencers.groupMapReduce(_.id)(_ => 1)(_ + _)
    availableSequencers
      .flatMap { sequencer =>
        // alias must be unique so if we have duplicates we add the sv name
        val aliasName =
          if (publishersPerSequencerId.getOrElse(sequencer.id, 0) > 1)
            s"${sequencer.id.toProtoPrimitive}-${sequencer.svName}"
          else sequencer.id.toProtoPrimitive
        // connections with an invalid alias or url are ignored
        (for {
          sequencerAlias <- SequencerAlias.create(aliasName)
          grpcSequencerConnection <- GrpcSequencerConnection.create(
            sequencer.url,
            None,
            sequencerAlias,
            sequencerId = Some(sequencer.id),
          )
        } yield grpcSequencerConnection).toOption
      }
  }

}
