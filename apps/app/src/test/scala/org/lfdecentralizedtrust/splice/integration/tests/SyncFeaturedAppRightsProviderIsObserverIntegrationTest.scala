// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.integration.tests

import com.digitalasset.canton.config.NonNegativeFiniteDuration
import com.digitalasset.canton.topology.PartyId
import org.lfdecentralizedtrust.splice.codegen.java.splice.amulet.FeaturedAppRight
import org.lfdecentralizedtrust.splice.codegen.java.splice.amuletconfig.PackageConfig
import org.lfdecentralizedtrust.splice.config.ConfigTransforms
import org.lfdecentralizedtrust.splice.config.ConfigTransforms.{
  ConfigurableApp,
  updateAutomationConfig,
}
import org.lfdecentralizedtrust.splice.environment.DarResources
import org.lfdecentralizedtrust.splice.integration.EnvironmentDefinition
import org.lfdecentralizedtrust.splice.store.PageLimit
import org.lfdecentralizedtrust.splice.sv.automation.delegatebased.SyncFeaturedAppRightsProviderIsObserverTrigger
import org.lfdecentralizedtrust.splice.util.{
  AmuletConfigSchedule,
  AmuletConfigUtil,
  SvTestUtil,
  SwitchOverTimes,
}

import scala.concurrent.duration.*
import scala.jdk.OptionConverters.*

/** Tests that `SyncFeaturedAppRightsProviderIsObserverTrigger` syncs `providerIsObserver` on featured
  * app rights to the `cip-127/hide-featured-app-right-from-provider` switch-over. Alice's validator
  * vets only the minimal package versions, while the DSO and bob's validator vet the latest ones
  * after a package config vote. The trigger syncs only the rights of providers that vet a supporting
  * amulet version in both directions: making a provider an observer also makes its participant an
  * informee of the new right, which needs the new package versions.
  */
@org.lfdecentralizedtrust.splice.util.scalatesttags.SpliceDsoGovernance_0_1_33
class SyncFeaturedAppRightsProviderIsObserverIntegrationTest
    extends ExpiryWithMinimalVettedPackagesIntegrationTestBase
    with AmuletConfigUtil
    with SvTestUtil {

  override protected val enablePersistedUnavailableParties: Boolean = true

  override def environmentDefinition: EnvironmentDefinition =
    super.environmentDefinition
      // bob's validator must see the voted package config to vet the latest versions
      .withReducedAmuletRulesCacheTTL()
      .addConfigTransforms((_, c) =>
        updateAutomationConfig(ConfigurableApp.Sv)(
          _.withPausedTrigger[SyncFeaturedAppRightsProviderIsObserverTrigger]
        )(c)
      )
      .addConfigTransforms((_, c) =>
        // The test changes the vetting state, which must not be served from the cache
        ConfigTransforms.updateAllSvAppConfigs_(svConfig =>
          svConfig.copy(packageVettingCache =
            svConfig.packageVettingCache.copy(ttl = NonNegativeFiniteDuration.ofMillis(1))
          )
        )(c)
      )

  "Featured app rights are synced to the switch-over only for providers that vet a supporting amulet version" in {
    implicit env =>
      val alice = onboardWalletUser(aliceWalletClient, aliceValidatorBackend)
      val bob = onboardWalletUser(bobWalletClient, bobValidatorBackend)
      // A second provider on alice's validator, for a right that alice's validator observes
      val aliceValidator = aliceValidatorBackend.getValidatorPartyId()
      val dsoId = dsoParty.toProtoPrimitive
      val trigger =
        sv1Backend.dsoDelegateBasedAutomation
          .trigger[SyncFeaturedAppRightsProviderIsObserverTrigger]

      def rightOf(provider: PartyId) =
        dsoAcs
          .filterJava(FeaturedAppRight.COMPANION)(
            dsoParty,
            _.data.provider == provider.toProtoPrimitive,
          )
          .loneElement

      def outOfSyncProviders(providerShouldObserve: Boolean) =
        sv1Backend.appState.dsoStore
          .listOutOfSyncProviderObservedFeaturedAppRightsSample(
            providerShouldObserve,
            PageLimit.tryCreate(100),
          )
          .futureValue
          .map(_.payload.provider)

      def providerIsObserver(provider: PartyId) = rightOf(provider).data.providerIsObserver.toScala

      clue("Create a featured app right that alice's validator observes") {
        createAsDso()(
          new FeaturedAppRight(
            dsoId,
            aliceValidator.toProtoPrimitive,
            java.util.Optional.empty(),
            java.util.Optional.empty(),
            java.util.Optional.empty(),
            java.util.Optional.empty(),
            java.util.Optional.empty(),
          ).create
        )
      }

      clue("Vote in the latest package versions, which alice's validator does not vet") {
        val config = AmuletConfigSchedule(sv1ScanBackend.getAmuletRules())
          .getConfigAsOf(env.environment.clock.now)
        val latestPackageConfig = new PackageConfig(
          DarResources.amulet.latest.metadata.version.toString(),
          DarResources.amuletNameService.latest.metadata.version.toString(),
          DarResources.dsoGovernance.latest.metadata.version.toString(),
          DarResources.validatorLifecycle.latest.metadata.version.toString(),
          DarResources.wallet.latest.metadata.version.toString(),
          DarResources.walletPayments.latest.metadata.version.toString(),
        )
        setAmuletConfig(Seq((None, withPackageConfig(config, latestPackageConfig), config)))
      }

      // Only the latest amulet version has `providerIsObserver`, so the DSO must vet it before it
      // creates the rights below
      clue("sv1 vets the latest amulet version") {
        eventually() {
          getVettedPackageIds(
            sv1Backend.appState.participantAdminConnection,
            decentralizedSynchronizerId,
          ) should contain(DarResources.amulet.latest.packageId)
        }
      }

      clue("Create featured app rights that are hidden from alice and bob") {
        Seq(alice, bob).foreach(provider =>
          createAsDso()(
            new FeaturedAppRight(
              dsoId,
              provider.toProtoPrimitive,
              java.util.Optional.empty(),
              java.util.Optional.empty(),
              java.util.Optional.empty(),
              java.util.Optional.empty(),
              java.util.Optional.of(false),
            ).create
          )
        )
      }

      clue(
        "Before the switch-over, the trigger makes bob, but not alice, an observer of his right"
      ) {
        runTasksUntil(trigger, timeUntilSuccess = 60.seconds) {
          providerIsObserver(bob) shouldBe None
          outOfSyncProviders(true) shouldBe Seq(alice.toProtoPrimitive)
        }
        runExpectingNoTask(trigger)
        providerIsObserver(alice) shouldBe Some(false)
        providerIsObserver(aliceValidator) shouldBe None
      }

      actAndCheck(
        "Vote in the switch-over that hides featured app rights from their providers",
        setSvOperationsSwitchOverTime(
          SwitchOverTimes.HideFeaturedAppRightFromProvider,
          env.environment.clock.now,
        ),
      )(
        "The switch-over happened",
        _ =>
          SwitchOverTimes.hideFeaturedAppRightFromProvider(
            env.environment.clock,
            sv1Backend.getDsoInfo().dsoRules.payload,
          ) shouldBe true,
      )

      clue("After the switch-over, the trigger hides bob's, but not alice's validator's, right") {
        runTasksUntil(trigger, timeUntilSuccess = 60.seconds) {
          providerIsObserver(bob) shouldBe Some(false)
          outOfSyncProviders(false) shouldBe Seq(
            aliceValidator.toProtoPrimitive
          )
        }
        runExpectingNoTask(trigger)
        providerIsObserver(alice) shouldBe Some(false)
        providerIsObserver(aliceValidator) shouldBe None
      }
  }
}
