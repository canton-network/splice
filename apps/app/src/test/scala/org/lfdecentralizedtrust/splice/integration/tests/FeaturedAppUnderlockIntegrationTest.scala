package org.lfdecentralizedtrust.splice.integration.tests

import com.digitalasset.canton.config.NonNegativeFiniteDuration
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.logging.SuppressionRule
import com.digitalasset.canton.topology.PartyId
import org.lfdecentralizedtrust.splice.codegen.java.splice.dso.instruction.FeaturedAppUnderlockInstruction
import org.lfdecentralizedtrust.splice.config.ConfigTransforms
import org.lfdecentralizedtrust.splice.config.ConfigTransforms.{
  ConfigurableApp,
  updateAutomationConfig,
}
import org.lfdecentralizedtrust.splice.console.LedgerApiExtensions.RichPartyId
import org.lfdecentralizedtrust.splice.integration.EnvironmentDefinition
import org.lfdecentralizedtrust.splice.integration.tests.SpliceTests.{
  IntegrationTest,
  SpliceTestConsoleEnvironment,
}
import org.lfdecentralizedtrust.splice.sv.automation.confirmation.FeaturedAppUnderlockStatusUpdateTrigger
import org.lfdecentralizedtrust.splice.sv.automation.delegatebased.{
  ExecuteFeaturedAppUnderlockInstructionTrigger,
  ExpireFeaturedAppUnderlockInstructionTrigger,
  FeaturedAppPermanentUnderlockTrigger,
}
import org.lfdecentralizedtrust.splice.util.*
import org.slf4j.event.Level

import java.time.Instant
import scala.concurrent.duration.*

@org.lfdecentralizedtrust.splice.util.scalatesttags.SpliceDsoGovernance_0_1_33
class FeaturedAppUnderlockIntegrationTest
    extends IntegrationTest
    with WalletTestUtil
    with GovernanceLockTest
    with FeaturedAppUnderlockTestUtil
    with TriggerTestUtil
    with SvTestUtil {

  // The smallest amount a lock can have, so a single lock is enough to meet the threshold
  private val basicLockThreshold = minimumLockAmount

  override def environmentDefinition: SpliceEnvironmentDefinition =
    EnvironmentDefinition
      .simpleTopology1Sv(this.getClass.getSimpleName)
      .addConfigTransforms((_, config) =>
        withFeaturedAppUnderlockEnforcement(
          basicLockThreshold = Some(basicLockThreshold),
          gracePeriod = Some(NonNegativeFiniteDuration.ofSeconds(5)),
        )(config)
      )
      .addConfigTransforms((_, config) =>
        ConfigTransforms.updateAllSvAppConfigs_(
          _.copy(
            featuredAppUnderlockStatusUpdateInterval = NonNegativeFiniteDuration.ofSeconds(1)
          )
        )(config)
      )
      // Otherwise it archives charlie's suspended right before charlie locks enough
      .addConfigTransforms((_, config) =>
        updateAutomationConfig(ConfigurableApp.Sv)(
          _.withPausedTrigger[FeaturedAppPermanentUnderlockTrigger]
        )(config)
      )

  "create a single underlock instruction per featured app provider without locks" in {
    implicit env =>
      val alice = onboardWalletUser(aliceWalletClient, aliceValidatorBackend)
      val bob = onboardWalletUser(bobWalletClient, bobValidatorBackend)

      val (_, instructionsSeen) = actAndCheck(
        "alice and bob grant themselves a FeaturedAppRight without locking anything",
        Seq(aliceWalletClient, bobWalletClient).foreach(grantFeaturedAppRight),
      )(
        "the SVs record alice and bob as underlocked",
        _ =>
          Seq(alice, bob).map { provider =>
            // The instruction is either awaiting execution, or already executed and suspended the right
            val instructions = underlockInstructionsFor(provider)
            instructions.foreach(_.data.underlocked shouldBe true)
            if (instructions.isEmpty) isSuspended(provider) shouldBe true
            provider -> instructions.size
          },
      )

      clue("no duplicate instructions are created") {
        always(10.seconds, pollIntervalMs = 1000) {
          instructionsSeen.foreach { case (provider, seen) =>
            val numInstructions = underlockInstructionsFor(provider).size
            // Once executed, the right records the underlock, so no new instruction may appear
            if (seen == 0) numInstructions shouldBe 0 else numInstructions should be <= 1
          }
        }
      }
  }

  "lift the suspension once a provider locks enough" in { implicit env =>
    val charlie = onboardWalletUser(charlieWalletClient, aliceValidatorBackend)
    charlieWalletClient.tap(basicLockThreshold)

    actAndCheck(
      "charlie grants himself a FeaturedAppRight without locking anything",
      grantFeaturedAppRight(charlieWalletClient),
    )(
      "charlie's right is suspended",
      _ => {
        isSuspended(charlie) shouldBe true
      },
    )

    actAndCheck(
      "charlie locks enough for a basic featured app",
      // The lock starts out provisional, and is converted to a full lock as charlie has a right
      tsv1Operations.createGovernanceLock(
        aliceValidatorBackend.participantClientWithAdminToken,
        RichPartyId.local(charlie),
        lockKind = GovernanceLockUtil.LockKind.ProvisionalFeaturedApp,
        lockSubject = charlie.toProtoPrimitive,
        amount = basicLockThreshold,
        LockControllers(),
      ),
    )(
      "charlie's suspension is lifted",
      _ => {
        isSuspended(charlie) shouldBe false
      },
    )
  }

  "archive a suspended featured app right once its grace period has passed" in { implicit env =>
    val provider = bobValidatorBackend.getValidatorPartyId()
    val trigger =
      sv1Backend.dsoDelegateBasedAutomation.trigger[FeaturedAppPermanentUnderlockTrigger]

    actAndCheck(
      "bob's validator grants itself a FeaturedAppRight without locking anything",
      eventuallySucceeds() {
        bobValidatorWalletClient.selfGrantFeaturedAppRight()
      },
    )(
      "the right is suspended",
      _ => {
        isSuspended(provider) shouldBe true
      },
    )

    clue("the trigger archives the right once its grace period has passed") {
      // The trigger also archives the rights suspended in earlier tests, so
      // one run may not cover this right.
      runTasksUntil(trigger)(featuredAppRightsFor(provider) shouldBe empty)
    }
  }

  "archive an expired instruction by expiring or executing it" in { implicit env =>
    val alice = onboardWalletUser(aliceWalletClient, aliceValidatorBackend)
    val expiredAt = Instant.now().minusSeconds(60)

    // expiry trigger runs
    setTriggersWithin(
      triggersToPauseAtStart = Seq(statusUpdateTrigger, executeTrigger)
    ) {
      grantFeaturedAppRight(aliceWalletClient)
      loggerFactory.assertEventuallyLogsSeq(
        SuppressionRule.LevelAndAbove(Level.WARN)
      )(
        actAndCheck(
          "the DSO party creates an expired instruction for alice, who has " +
            "a right",
          createUnderlockInstruction(alice, expiredAt),
        )(
          "the expiry trigger archives it, and alice's right is not suspended",
          _ => {
            underlockInstructionsFor(alice) shouldBe empty
            isSuspended(alice) shouldBe false
          },
        ),
        entries =>
          forAtLeast(1, entries)(
            _.warningMessage should include(
              "Expired FeaturedAppUnderlockInstruction"
            )
          ),
      )
    }

    // execute trigger runs
    setTriggersWithin(
      triggersToPauseAtStart = Seq(statusUpdateTrigger, expireTrigger)
    ) {
      actAndCheck(
        "the DSO party creates another expired instruction for alice",
        createUnderlockInstruction(alice, expiredAt),
      )(
        "the execute trigger executes it and suspends alice's right",
        _ => {
          underlockInstructionsFor(alice) shouldBe empty
          isSuspended(alice) shouldBe true
        },
      )
    }
  }

  "execute an instruction only when its provider has a featured app right" in { implicit env =>
    val alice = onboardWalletUser(aliceWalletClient, aliceValidatorBackend)
    val bob = onboardWalletUser(bobWalletClient, bobValidatorBackend)
    val expiresAt = Instant.now().plusSeconds(3600)
    withStatusUpdateTriggerPaused {
      grantFeaturedAppRight(aliceWalletClient)
      // The SV store ingests in ledger order, so once the trigger has
      // executed alice's instruction, it has also seen bob's.
      actAndCheck(
        "the DSO party creates underlock instructions for bob, who has " +
          "no right, and then for alice", {
          createUnderlockInstruction(bob, expiresAt)
          createUnderlockInstruction(alice, expiresAt)
        },
      )(
        "alice's instruction is executed and bob's is left",
        _ => {
          underlockInstructionsFor(alice) shouldBe empty
          isSuspended(alice) shouldBe true
          underlockInstructionsFor(bob) should have size 1
        },
      )
      actAndCheck(
        "bob grants himself a featured app right",
        grantFeaturedAppRight(bobWalletClient),
      )(
        "bob's instruction is executed",
        _ => {
          underlockInstructionsFor(bob) shouldBe empty
          isSuspended(bob) shouldBe true
        },
      )
    }
  }

  "keep suspensions while the switch-over is in the future, lift one once its provider locks enough, and archive the other once it passes again" in {
    implicit env =>
      val provider = aliceValidatorBackend.getValidatorPartyId()
      val underlockedProvider = bobValidatorBackend.getValidatorPartyId()
      val permanentUnderlockTrigger =
        sv1Backend.dsoDelegateBasedAutomation.trigger[FeaturedAppPermanentUnderlockTrigger]
      def enforcementEnabled() =
        SwitchOverTimes.hasSwitchedOverAsOf(
          env.environment.clock.now,
          sv1Backend.getDsoInfo().dsoRules.payload,
          SwitchOverTimes.EnableFeaturedAppUnderlockEnforcement,
        )
      // Also holds if a right of bob's validator from an earlier test was not archived
      def allRightsSuspended(p: PartyId) =
        featuredAppRightsFor(p).map(
          _.data.underlockPermanentAt.isPresent
        ) should (not be empty and contain only true)
      aliceValidatorWalletClient.tap(basicLockThreshold)

      actAndCheck(
        "alice's validator grants itself a FeaturedAppRight without locking anything",
        eventuallySucceeds() {
          aliceValidatorWalletClient.selfGrantFeaturedAppRight()
        },
      )(
        "the right is suspended",
        _ => isSuspended(provider) shouldBe true,
      )

      actAndCheck(
        "bob's validator grants itself another FeaturedAppRight without locking anything",
        eventuallySucceeds() {
          bobValidatorWalletClient.selfGrantFeaturedAppRight()
        },
      )(
        "the right is suspended",
        _ => allRightsSuspended(underlockedProvider),
      )

      actAndCheck(
        "the SVs move the underlock enforcement switch-over a day into the future",
        setSvOperationsSwitchOverTime(
          SwitchOverTimes.EnableFeaturedAppUnderlockEnforcement,
          env.environment.clock.now.plus(java.time.Duration.ofDays(1)),
        ),
      )(
        "enforcement is disabled",
        _ => enforcementEnabled() shouldBe false,
      )

      clue("the suspensions stay, and their grace periods pass without an archive") {
        // The grace period is 5 seconds, and the status update trigger runs every second
        always(10.seconds, pollIntervalMs = 1000) {
          isSuspended(provider) shouldBe true
          allRightsSuspended(underlockedProvider)
          forAll(Seq(provider, underlockedProvider))(underlockInstructionsFor(_) shouldBe empty)
        }
        runExpectingNoTask(permanentUnderlockTrigger)
      }

      actAndCheck(
        "alice's validator locks enough for a basic featured app",
        // The lock starts out provisional, and is converted to a full lock as the provider has a right
        tsv1Operations.createGovernanceLock(
          aliceValidatorBackend.participantClientWithAdminToken,
          RichPartyId.local(provider),
          lockKind = GovernanceLockUtil.LockKind.ProvisionalFeaturedApp,
          lockSubject = provider.toProtoPrimitive,
          amount = basicLockThreshold,
          LockControllers(),
        ),
      )(
        "the suspension is lifted while enforcement is still disabled",
        _ => {
          isSuspended(provider) shouldBe false
          enforcementEnabled() shouldBe false
        },
      )

      actAndCheck(
        "the SVs restore the switch-over",
        setSvOperationsSwitchOverTime(
          SwitchOverTimes.EnableFeaturedAppUnderlockEnforcement,
          CantonTimestamp.Epoch,
        ),
      )(
        "enforcement is enabled",
        _ => enforcementEnabled() shouldBe true,
      )

      clue(
        "the right whose grace period passed while enforcement was disabled is archived, " +
          "and the lifted right stays"
      ) {
        // The trigger also archives the rights suspended in earlier tests, so
        // one run may not cover this right.
        runTasksUntil(permanentUnderlockTrigger)(
          featuredAppRightsFor(underlockedProvider) shouldBe empty
        )
        featuredAppRightsFor(provider) should not be empty
      }
  }

  /** Runs `block` with the status update trigger paused to ensure that the
    * status update trigger doesn't create underlock instructions outside of
    * this test.
    */
  private def withStatusUpdateTriggerPaused[T](block: => T)(implicit
      env: SpliceTestConsoleEnvironment
  ): T =
    setTriggersWithin(triggersToPauseAtStart = Seq(statusUpdateTrigger))(block)

  private def statusUpdateTrigger(implicit env: SpliceTestConsoleEnvironment) =
    sv1Backend.dsoAutomation.trigger[FeaturedAppUnderlockStatusUpdateTrigger]

  private def executeTrigger(implicit env: SpliceTestConsoleEnvironment) =
    sv1Backend.dsoDelegateBasedAutomation
      .trigger[ExecuteFeaturedAppUnderlockInstructionTrigger]

  private def expireTrigger(implicit env: SpliceTestConsoleEnvironment) =
    sv1Backend.dsoDelegateBasedAutomation
      .trigger[ExpireFeaturedAppUnderlockInstructionTrigger]

  private def createUnderlockInstruction(
      provider: PartyId,
      expiresAt: Instant,
  )(implicit env: SpliceTestConsoleEnvironment): Unit = {
    sv1Backend.participantClientWithAdminToken.ledger_api_extensions.commands
      .submitWithResult(
        userId = sv1Backend.config.ledgerApiUser,
        actAs = Seq(dsoParty),
        readAs = Seq.empty,
        update = new FeaturedAppUnderlockInstruction(
          dsoParty.toProtoPrimitive,
          provider.toProtoPrimitive,
          true,
          expiresAt,
        ).create,
      )
    ()
  }
}
