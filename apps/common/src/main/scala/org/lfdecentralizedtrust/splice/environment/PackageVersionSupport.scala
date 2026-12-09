// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.environment

import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.logging.{NamedLoggerFactory, NamedLogging}
import com.digitalasset.canton.logging.pretty.Pretty
import com.digitalasset.canton.logging.pretty.Pretty.{param, prettyOfClass}
import com.digitalasset.canton.topology.{PartyId, SynchronizerId}
import com.digitalasset.canton.tracing.TraceContext
import com.digitalasset.canton.util.ShowUtil.ShowStringSyntax
import com.digitalasset.daml.lf.data.Ref.PackageVersion
import com.digitalasset.daml.lf.language.Ast
import org.lfdecentralizedtrust.splice.environment.PackageVersionSupport.FeatureSupport

import scala.concurrent.{ExecutionContext, Future}

trait PackageVersionSupport extends NamedLogging {

  def supportsMergeDuplicatedValidatorLicense(
      dsoGovernanceParties: Seq[PartyId],
      amuletParties: Seq[PartyId],
      now: CantonTimestamp,
  )(implicit
      tc: TraceContext
  ): Future[FeatureSupport] = {
    isDarSupported(
      Seq(
        (PackageIdResolver.Package.SpliceDsoGovernance -> dsoGovernanceParties),
        (PackageIdResolver.Package.SpliceAmulet -> amuletParties),
      ),
      now,
      DarResources.dsoGovernance,
      DarResources.dsoGovernance_0_1_8,
      ignoreRedundantCheck = true,
      // ValidatorLicense contracts can stick around for parties that are no longer on the network and don't upgrade beyond the minimum version.
      // Without the version check our trigger currently gets confused.
    )
  }

  def supportsAmuletAllocationV2(
      parties: Seq[PartyId],
      now: CantonTimestamp,
  )(implicit
      tc: TraceContext
  ): Future[FeatureSupport] = {
    isDarSupported(
      Seq(
        PackageIdResolver.Package.SpliceAmulet -> parties
      ),
      now,
      DarResources.amulet,
      DarResources.amulet_0_1_21,
      ignoreRedundantCheck = false,
    )
  }

  def supportsGovernanceLock(
      parties: Seq[PartyId],
      now: CantonTimestamp,
  )(implicit
      tc: TraceContext
  ): Future[FeatureSupport] = {
    isDarSupported(
      Seq(
        PackageIdResolver.Package.SpliceAmulet -> parties
      ),
      now,
      DarResources.amulet,
      DarResources.amulet_0_1_25,
      ignoreRedundantCheck = false,
    )
  }

  def supportsFeaturedAppUnderlock(
      parties: Seq[PartyId],
      now: CantonTimestamp,
  )(implicit
      tc: TraceContext
  ): Future[FeatureSupport] =
    isDarSupported(
      parties,
      PackageIdResolver.Package.SpliceDsoGovernance,
      now,
      DarResources.dsoGovernance,
      DarResources.dsoGovernance_0_1_33,
      ignoreRedundantCheck = false,
    )

  /** Whether `DsoRules_SyncFeaturedAppRightsProviderIsObserver` is available. */
  def supportsSyncFeaturedAppRightsProviderIsObserver(
      parties: Seq[PartyId],
      now: CantonTimestamp,
  )(implicit
      tc: TraceContext
  ): Future[FeatureSupport] =
    isDarSupported(
      parties,
      PackageIdResolver.Package.SpliceDsoGovernance,
      now,
      DarResources.dsoGovernance,
      DarResources.dsoGovernance_0_1_33,
      ignoreRedundantCheck = false,
    )

  def supportsGovernanceLockCustomControllers(
      parties: Seq[PartyId],
      now: CantonTimestamp,
  )(implicit
      tc: TraceContext
  ): Future[FeatureSupport] =
    isDarSupported(
      parties,
      PackageIdResolver.Package.SpliceAmulet,
      now,
      DarResources.amulet,
      DarResources.amulet_0_1_27,
      ignoreRedundantCheck = false,
    )

  // DedicatedSynchronizer (splice-amulet) and the votes to register, update and archive it
  // (splice-dso-governance) ship in the same bump. Vetting this splice-dso-governance version
  // implies vetting the splice-amulet version it depends on, so one check covers both.
  def supportsDedicatedSynchronizers(
      parties: Seq[PartyId],
      now: CantonTimestamp,
  )(implicit
      tc: TraceContext
  ): Future[FeatureSupport] = {
    isDarSupported(
      Seq(
        PackageIdResolver.Package.SpliceDsoGovernance -> parties
      ),
      now,
      DarResources.dsoGovernance,
      DarResources.dsoGovernance_0_1_32,
      ignoreRedundantCheck = false,
    )
  }

  /** Whether DsoRules_SetSynchronizerNodeConfig takes the node states of the other SVs to check
    * that an SV does not claim the sequencer or mediator id of another SV.
    */
  def supportsSynchronizerNodeIdClaimsCheck(
      dsoGovernanceParties: Seq[PartyId],
      now: CantonTimestamp,
  )(implicit
      tc: TraceContext
  ): Future[FeatureSupport] = {
    isDarSupported(
      Seq(
        PackageIdResolver.Package.SpliceDsoGovernance -> dsoGovernanceParties
      ),
      now,
      DarResources.dsoGovernance,
      DarResources.dsoGovernance_0_1_32,
      ignoreRedundantCheck = false,
    )
  }

  def supportsTbarV1_1(parties: Seq[PartyId], now: CantonTimestamp)(implicit
      tc: TraceContext
  ): Future[FeatureSupport] =
    isDarSupported(
      parties,
      PackageIdResolver.Package.SpliceAmulet,
      now,
      DarResources.amulet,
      DarResources.amulet_0_1_25,
      ignoreRedundantCheck = true,
    )

  def supportsUnclaimedRewardsBurn(parties: Seq[PartyId], now: CantonTimestamp)(implicit
      tc: TraceContext
  ): Future[FeatureSupport] =
    isDarSupported(
      parties,
      PackageIdResolver.Package.SpliceDsoGovernance,
      now,
      DarResources.dsoGovernance,
      DarResources.dsoGovernance_0_1_32,
      ignoreRedundantCheck = true,
    )

  /** The ids of the packages the ledger prefers for the given package requirements, i.e., for each package
    * the newest version vetted by all of its parties.
    */
  def getPreferredPackageIds(
      packageRequirements: Seq[(PackageIdResolver.Package, Seq[PartyId])],
      at: CantonTimestamp,
  )(implicit tc: TraceContext): Future[Seq[String]]

  private def isDarSupported(
      parties: Seq[PartyId],
      packageId: PackageIdResolver.Package,
      at: CantonTimestamp,
      packageResource: PackageResource,
      dar: DarResource,
      ignoreRedundantCheck: Boolean,
  )(implicit tc: TraceContext): Future[FeatureSupport] =
    isDarSupported(Seq(packageId -> parties), at, packageResource, dar, ignoreRedundantCheck)

  private def isDarSupported(
      packageRequirements: Seq[(PackageIdResolver.Package, Seq[PartyId])],
      at: CantonTimestamp,
      packageResource: PackageResource,
      dar: DarResource,
      ignoreRedundantCheck: Boolean,
  )(implicit tc: TraceContext): Future[FeatureSupport] = {
    require(packageRequirements.exists(_._1.packageName == dar.metadata.name))
    require(packageRequirements.forall(_._2.nonEmpty))
    require(packageResource.minimumInitialization.metadata.name == dar.metadata.name)
    if (
      !ignoreRedundantCheck && packageResource.minimumInitialization.metadata.version >= dar.metadata.version
    ) {
      logger.warn(
        s"Package version check for ${dar.metadata.name} at version ${dar.metadata.version} is redundant, minimum version: ${packageResource.minimumInitialization.metadata.version}"
      )
    }
    isPackageSupported(packageRequirements, at, dar.metadata)
  }

  def isPackageSupported(
      packageRequirements: Seq[(PackageIdResolver.Package, Seq[PartyId])],
      at: CantonTimestamp,
      metadata: Ast.PackageMetadata,
  )(implicit
      tc: TraceContext
  ): Future[FeatureSupport]

}

class TopologyAwarePackageVersionSupport private[environment] (
    synchronizerId: SynchronizerId,
    connection: BaseLedgerConnection,
    protected val loggerFactory: NamedLoggerFactory,
)(implicit ec: ExecutionContext)
    extends PackageVersionSupport {

  override def getPreferredPackageIds(
      packageRequirements: Seq[(PackageIdResolver.Package, Seq[PartyId])],
      at: CantonTimestamp,
  )(implicit tc: TraceContext): Future[Seq[String]] =
    connection
      .getSupportedPackageVersion(
        synchronizerId,
        packageRequirements.map { case (k, v) => k.packageName -> v },
        at,
      )
      .map(_.map(_.packageId))

  override def isPackageSupported(
      packageRequirements: Seq[(PackageIdResolver.Package, Seq[PartyId])],
      at: CantonTimestamp,
      metadata: Ast.PackageMetadata,
  )(implicit tc: TraceContext): Future[FeatureSupport] = {
    connection
      .getSupportedPackageVersion(
        synchronizerId,
        packageRequirements.map({ case (k, v) => k.packageName -> v }),
        at,
      )
      .map { packageReferences =>
        val isFeatureSupported = packageReferences.exists { packageReference =>
          PackageVersion.assertFromString(
            packageReference.packageVersion
          ) >= metadata.version && packageReference.packageName == metadata.name
        }
        FeatureSupport(
          supported = isFeatureSupported,
          packageReferences.map(_.packageId).toList,
        )
      }
  }
}

object PackageVersionSupport {

  case class FeatureSupport(
      supported: Boolean,
      packageIds: Seq[String],
  )

  object FeatureSupport {

    implicit val featureSupportPretty: Pretty[FeatureSupport] = prettyOfClass(
      param("supported", t => t.supported),
      param("prefferredPackageIds", _.packageIds.map(_.singleQuoted)),
    )
  }

  def createPackageVersionSupport(
      synchronizerId: SynchronizerId,
      connection: BaseLedgerConnection,
      loggerFactory: NamedLoggerFactory,
  )(implicit ec: ExecutionContext): PackageVersionSupport = {
    new TopologyAwarePackageVersionSupport(synchronizerId, connection, loggerFactory)

  }
}
