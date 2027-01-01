package org.lfdecentralizedtrust.splice.integration.tests

import org.lfdecentralizedtrust.splice.automation.Trigger
import org.lfdecentralizedtrust.splice.codegen.java.splice.amulet.{
  UnclaimedActivityRecord,
  UnclaimedReward,
}
import org.lfdecentralizedtrust.splice.codegen.java.splice.dso.instruction.UnclaimedRewardsBurnInstruction
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.actionrequiringconfirmation.ARC_DsoRules
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.dsorules_actionrequiringconfirmation.{
  SRARC_CreateUnallocatedUnclaimedActivityRecord,
  SRARC_CreateUnclaimedRewardsBurnInstruction,
}
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.{
  ActionRequiringConfirmation,
  DsoRules_CreateUnallocatedUnclaimedActivityRecord,
  DsoRules_CreateUnclaimedRewardsBurnInstruction,
  DsoRules_RequestVote,
  Reason,
}
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.UnallocatedUnclaimedActivityRecord
import org.lfdecentralizedtrust.splice.console.ValidatorAppBackendReference
import org.lfdecentralizedtrust.splice.integration.EnvironmentDefinition
import org.lfdecentralizedtrust.splice.store.PageLimit
import org.lfdecentralizedtrust.splice.sv.automation.confirmation.SummarizingMiningRoundTrigger
import org.lfdecentralizedtrust.splice.sv.automation.delegatebased.{
  ExecuteUnclaimedRewardsBurnInstructionTrigger,
  ExecuteConfirmedActionTrigger,
  MergeUnclaimedRewardsTrigger,
  ExpireRewardCouponV2Trigger,
  ExpireRewardCouponsTrigger,
  AllocateUnallocatedUnclaimedActivityRecordTrigger,
  ExpiredUnallocatedUnclaimedActivityRecordTrigger,
  ExpiredUnclaimedActivityRecordTrigger,
}
import org.lfdecentralizedtrust.splice.integration.tests.SpliceTests.SpliceTestConsoleEnvironment
import org.lfdecentralizedtrust.splice.util.Tags
import org.lfdecentralizedtrust.splice.util.TriggerTestUtil
import org.lfdecentralizedtrust.splice.util.WalletTestUtil
import org.lfdecentralizedtrust.splice.wallet.automation.CollectRewardsAndMergeAmuletsTrigger
import com.daml.ledger.javaapi.data.Identifier
import com.digitalasset.canton.discard.Implicits.DiscardOps
import com.digitalasset.canton.logging.SuppressionRule
import org.slf4j.event.Level

import java.util.Optional
import scala.jdk.CollectionConverters.*
import java.time.Instant
import java.time.temporal.ChronoUnit

import scala.concurrent.duration.*

@org.lfdecentralizedtrust.splice.util.scalatesttags.SpliceDsoGovernance_0_1_14
@org.lfdecentralizedtrust.splice.util.scalatesttags.SpliceAmulet_0_1_10
class UnclaimedActivityRecordIntegrationTest
    extends SvIntegrationTestBase
    with TriggerTestUtil
    with WalletTestUtil {

  override def environmentDefinition
      : org.lfdecentralizedtrust.splice.integration.EnvironmentDefinition =
    EnvironmentDefinition
      .simpleTopology1Sv(this.getClass.getSimpleName)

  override protected lazy val sanityChecksIgnoredRootCreates: Seq[Identifier] = Seq(
    UnclaimedReward.TEMPLATE_ID_WITH_PACKAGE_ID
  )

  private def allocateTriggers(implicit env: SpliceTestConsoleEnvironment): Seq[Trigger] =
    activeSvs.map(
      _.dsoDelegateBasedAutomation.trigger[AllocateUnallocatedUnclaimedActivityRecordTrigger]
    )

  private def expiredUnallocatedTriggers(implicit env: SpliceTestConsoleEnvironment): Seq[Trigger] =
    activeSvs.map(
      _.dsoDelegateBasedAutomation.trigger[ExpiredUnallocatedUnclaimedActivityRecordTrigger]
    )

  private def expiredUnclaimedTriggers(implicit env: SpliceTestConsoleEnvironment): Seq[Trigger] =
    activeSvs.map(_.dsoDelegateBasedAutomation.trigger[ExpiredUnclaimedActivityRecordTrigger])

  private def mergeAmuletsTrigger(
      validatorBackend: ValidatorAppBackendReference,
      userName: String,
  ): Trigger =
    validatorBackend
      .userWalletAutomation(userName)
      .futureValue
      .trigger[CollectRewardsAndMergeAmuletsTrigger]

  private val burnReason = "escrowed SV missed milestone 1"

  private def burnTrigger(implicit env: SpliceTestConsoleEnvironment) =
    sv1Backend.dsoDelegateBasedAutomation.trigger[ExecuteUnclaimedRewardsBurnInstructionTrigger]

  private def poolChangingTriggers(implicit env: SpliceTestConsoleEnvironment): Seq[Trigger] = {
    val delegateBased = sv1Backend.dsoDelegateBasedAutomation
    Seq[Trigger](
      sv1Backend.dsoAutomation.trigger[SummarizingMiningRoundTrigger],
      delegateBased.trigger[ExecuteConfirmedActionTrigger],
      delegateBased.trigger[ExpireRewardCouponsTrigger],
      delegateBased.trigger[ExpireRewardCouponV2Trigger],
      delegateBased.trigger[MergeUnclaimedRewardsTrigger],
    )
  }

  private def poolRewards()(implicit
      env: SpliceTestConsoleEnvironment
  ): Map[UnclaimedReward.ContractId, BigDecimal] =
    sv1Backend.participantClient.ledger_api_extensions.acs
      .filterJava(UnclaimedReward.COMPANION)(dsoParty)
      .map(r => r.id -> BigDecimal(r.data.amount))
      .toMap

  private def poolTotal()(implicit env: SpliceTestConsoleEnvironment): BigDecimal =
    poolRewards().values.sum

  private def burnInstructions()(implicit env: SpliceTestConsoleEnvironment) =
    sv1Backend.participantClient.ledger_api_extensions.acs
      .filterJava(UnclaimedRewardsBurnInstruction.COMPANION)(dsoParty)

  private def burnAction(amount: BigDecimal): ActionRequiringConfirmation =
    new ARC_DsoRules(
      new SRARC_CreateUnclaimedRewardsBurnInstruction(
        new DsoRules_CreateUnclaimedRewardsBurnInstruction(amount.bigDecimal, burnReason)
      )
    )

  private def requestBurnVoteOnLedger(
      amount: BigDecimal
  )(implicit env: SpliceTestConsoleEnvironment): Unit = {
    val sv1Party = sv1Backend.getDsoInfo().svParty
    val dsoRules = sv1Backend.getDsoInfo().dsoRules
    sv1Backend.participantClientWithAdminToken.ledger_api_extensions.commands
      .submitJava(
        actAs = Seq(sv1Party),
        readAs = Seq(dsoParty),
        commands = dsoRules.contractId
          .exerciseDsoRules_RequestVote(
            new DsoRules_RequestVote(
              sv1Party.toProtoPrimitive,
              burnAction(amount),
              new Reason("url", burnReason),
              Optional.of(dsoRules.payload.config.voteRequestTimeout),
              Optional.empty(),
            )
          )
          .commands
          .asScala
          .toSeq,
      )
      .discard
  }

  private def voteToBurn(amount: BigDecimal)(implicit env: SpliceTestConsoleEnvironment): Unit = {
    val sv1Party = sv1Backend.getDsoInfo().svParty
    sv1Backend.createVoteRequest(
      sv1Party.toProtoPrimitive,
      burnAction(amount),
      "url",
      burnReason,
      sv1Backend.getDsoInfo().dsoRules.payload.config.voteRequestTimeout,
      None,
    )
  }

  "An UnallocatedUnclaimedActivityRecord gets expired" in { implicit env =>
    val sv1Party = sv1Backend.getDsoInfo().svParty
    val aliceUserName = aliceWalletClient.config.ledgerApiUser
    val aliceParty = aliceValidatorBackend.onboardUser(aliceUserName)
    val amountToMint = 15.0

    createUnclaimedReward(
      sv1ValidatorBackend.participantClientWithAdminToken,
      sv1WalletClient.config.ledgerApiUser,
      amountToMint,
    )
    waitForSv1UnclaimedRewards(amountToMint)

    loggerFactory.assertEventuallyLogsSeq(
      SuppressionRule.forLogger[ExpiredUnallocatedUnclaimedActivityRecordTrigger] &&
        SuppressionRule.LevelAndAbove(Level.WARN)
    )(
      setTriggersWithin(
        triggersToPauseAtStart = allocateTriggers
      ) {
        setTriggersWithin(
          triggersToPauseAtStart = expiredUnallocatedTriggers,
          triggersToResumeAtStart = Seq.empty,
        ) {
          actAndCheck(
            "Creating vote request", {
              val action = new ARC_DsoRules(
                new SRARC_CreateUnallocatedUnclaimedActivityRecord(
                  new DsoRules_CreateUnallocatedUnclaimedActivityRecord(
                    aliceParty.toProtoPrimitive,
                    BigDecimal(amountToMint).bigDecimal,
                    "alice is doing great - vote",
                    Instant.now().plus(10, ChronoUnit.SECONDS),
                  )
                )
              )
              sv1Backend.createVoteRequest(
                sv1Party.toProtoPrimitive,
                action,
                "url",
                "alice is doing great",
                sv1Backend.getDsoInfo().dsoRules.payload.config.voteRequestTimeout,
                None,
              )
            },
          )(
            "vote request and UnallocatedUnclaimedActivityRecord have been created",
            _ => {
              sv1Backend.participantClient.ledger_api_extensions.acs
                .filterJava(UnallocatedUnclaimedActivityRecord.COMPANION)(
                  dsoParty
                ) should not be empty withClue "UnallocatedUnclaimedActivityRecord"
            },
          )
        }

        clue("UnallocatedUnclaimedActivityRecord gets archived") {
          eventually(60.seconds) {
            sv1Backend.participantClient.ledger_api_extensions.acs
              .filterJava(UnallocatedUnclaimedActivityRecord.COMPANION)(
                dsoParty
              ) shouldBe empty withClue "UnallocatedUnclaimedActivityRecord"
          }
        }
      },
      logs => {
        logs should not be empty
        forAll(logs)(_.message should include("expired without being allocated"))
      },
    )
  }

  "An UnclaimedActivityRecord gets expired" in { implicit env =>
    val sv1UserId = sv1WalletClient.config.ledgerApiUser
    val sv1Party = sv1Backend.getDsoInfo().svParty
    val aliceUserName = aliceWalletClient.config.ledgerApiUser
    val aliceParty = aliceValidatorBackend.onboardUser(aliceUserName)
    val amountToMint = 15.0
    val unclaimedRewardsToMint = Seq(15.0)

    clue("Mint some unclaimed rewards") {
      unclaimedRewardsToMint.foreach { amount =>
        createUnclaimedReward(
          sv1ValidatorBackend.participantClientWithAdminToken,
          sv1UserId,
          amount,
        )
      }
      sv1Backend.participantClient.ledger_api_extensions.acs
        .filterJava(UnclaimedReward.COMPANION)(
          dsoParty
        ) should not be empty withClue "UnclaimedReward"
      waitForSv1UnclaimedRewards(amountToMint)
    }

    setTriggersWithin(
      triggersToPauseAtStart = Seq(mergeAmuletsTrigger(aliceValidatorBackend, aliceUserName))
    ) {
      setTriggersWithin(
        triggersToPauseAtStart = expiredUnallocatedTriggers ++ expiredUnclaimedTriggers
      ) {
        actAndCheck(
          "Creating vote request", {
            val action = new ARC_DsoRules(
              new SRARC_CreateUnallocatedUnclaimedActivityRecord(
                new DsoRules_CreateUnallocatedUnclaimedActivityRecord(
                  aliceParty.toProtoPrimitive,
                  BigDecimal(amountToMint).bigDecimal,
                  "alice is doing great - vote",
                  Instant.now().plus(10, ChronoUnit.SECONDS),
                )
              )
            )
            sv1Backend.createVoteRequest(
              sv1Party.toProtoPrimitive,
              action,
              "url",
              "alice is doing great",
              sv1Backend.getDsoInfo().dsoRules.payload.config.voteRequestTimeout,
              None,
            )
          },
        )(
          "UnclaimedActivityRecord has been created",
          _ => {
            sv1Backend.participantClient.ledger_api_extensions.acs
              .filterJava(UnclaimedActivityRecord.COMPANION)(
                dsoParty
              ) should not be empty withClue "UnclaimedActivityRecord"
            sv1Backend.participantClient.ledger_api_extensions.acs
              .filterJava(UnclaimedReward.COMPANION)(
                dsoParty
              ) shouldBe empty withClue "UnclaimedReward"
          },
        )
      }

      clue("UnclaimedActivityRecord gets archived") {
        eventually(60.seconds) {
          sv1Backend.participantClient.ledger_api_extensions.acs
            .filterJava(UnclaimedActivityRecord.COMPANION)(
              dsoParty
            ) shouldBe empty withClue "UnclaimedActivityRecord"
        }
      }
    }
  }

  "Amulet gets minted" in { implicit env =>
    val sv1UserId = sv1WalletClient.config.ledgerApiUser
    val sv1Party = sv1Backend.getDsoInfo().svParty
    val aliceUserName = aliceWalletClient.config.ledgerApiUser
    val aliceParty = aliceValidatorBackend.onboardUser(aliceUserName)
    val unclaimedRewardsToMint = Seq(12.0, 2.0, 5.0)
    val amountToMint = 15.0

    aliceWalletClient.list().amulets should have length 0

    clue("Mint some unclaimed rewards") {
      unclaimedRewardsToMint.foreach { amount =>
        createUnclaimedReward(
          sv1ValidatorBackend.participantClientWithAdminToken,
          sv1UserId,
          amount,
        )
      }
      sv1Backend.participantClient.ledger_api_extensions.acs
        .filterJava(UnclaimedReward.COMPANION)(
          dsoParty
        ) should not be empty withClue "UnclaimedReward"
      waitForSv1UnclaimedRewards(amountToMint)
    }

    setTriggersWithin(
      triggersToPauseAtStart = Seq(mergeAmuletsTrigger(aliceValidatorBackend, aliceUserName)),
      triggersToResumeAtStart = Seq.empty,
    ) {
      actAndCheck(
        "Creating vote request", {
          val action = new ARC_DsoRules(
            new SRARC_CreateUnallocatedUnclaimedActivityRecord(
              new DsoRules_CreateUnallocatedUnclaimedActivityRecord(
                aliceParty.toProtoPrimitive,
                BigDecimal(amountToMint).bigDecimal,
                "alice is doing great - vote",
                Instant.now().plus(1, ChronoUnit.DAYS),
              )
            )
          )
          sv1Backend.createVoteRequest(
            sv1Party.toProtoPrimitive,
            action,
            "url",
            "alice is doing great",
            sv1Backend.getDsoInfo().dsoRules.payload.config.voteRequestTimeout,
            None,
          )
        },
      )(
        "UnclaimedActivityRecord has been created",
        _ => {
          sv1Backend.participantClient.ledger_api_extensions.acs
            .filterJava(UnclaimedActivityRecord.COMPANION)(
              dsoParty
            ) should not be empty withClue "UnclaimedActivityRecord"

          val unclaimedRewardLeftover: BigDecimal =
            sv1Backend.participantClient.ledger_api_extensions.acs
              .filterJava(UnclaimedReward.COMPANION)(dsoParty)
              .map(r => scala.math.BigDecimal(r.data.amount))
              .sum
          unclaimedRewardLeftover shouldBe BigDecimal(unclaimedRewardsToMint.sum - amountToMint)
        },
      )
    }

    clue("Amulet gets minted") {
      eventually() {
        aliceWalletClient.list().amulets should have length 1
      }
    }

    clue("UnclaimedActivityRecord gets archived") {
      eventually() {
        sv1Backend.participantClient.ledger_api_extensions.acs
          .filterJava(UnclaimedActivityRecord.COMPANION)(
            dsoParty
          ) shouldBe empty withClue "UnclaimedActivityRecord"
      }
    }
  }
  "Unclaimed rewards get burned once the pool covers the voted amount" taggedAs (Tags.SpliceDsoGovernance_0_1_32) in {
    implicit env =>
      val sv1UserId = sv1WalletClient.config.ledgerApiUser

      setTriggersWithin(triggersToPauseAtStart = (burnTrigger: Trigger) +: poolChangingTriggers) {
        val amountToBurn = poolTotal() + BigDecimal(15)

        actAndCheck(
          "Add vote to burn more than the pool holds on the ledger",
          requestBurnVoteOnLedger(amountToBurn),
        )(
          "the vote creates a burn instruction with the voted amount and reason",
          _ => {
            val instruction = burnInstructions().loneElement.data
            BigDecimal(instruction.amount) shouldBe amountToBurn
            instruction.reason shouldBe burnReason
            sv1Backend.appState.dsoStore
              .listUnclaimedRewardsBurnInstructions(PageLimit.tryCreate(10))
              .futureValue should have length 1
          },
        )

        clue("The burn trigger has no task while the pool is short") {
          runExpectingNoTask(burnTrigger)
        }

        actAndCheck(
          "Add enough unclaimed rewards to cover the burn",
          Seq(BigDecimal(12), BigDecimal(5)).foreach(amount =>
            createUnclaimedReward(
              sv1ValidatorBackend.participantClientWithAdminToken,
              sv1UserId,
              amount,
            )
          ),
        )(
          "the pool covers the burn",
          _ => poolTotal() should be >= amountToBurn,
        )

        val rewardsBeforeBurn = poolRewards()
        runUntilTaskSucceeds(burnTrigger)

        burnInstructions() shouldBe empty
        val rewardsAfterBurn = poolRewards()
        val consumedTotal =
          rewardsBeforeBurn.view.filterKeys(!rewardsAfterBurn.contains(_)).values.sum
        val newRewardAmounts =
          rewardsAfterBurn.view.filterKeys(!rewardsBeforeBurn.contains(_)).values.toSeq
        val leftover = consumedTotal - amountToBurn
        leftover should be >= BigDecimal(0)
        if (leftover > 0) newRewardAmounts should contain(leftover)
        sv1Backend.participantClient.ledger_api_extensions.acs
          .filterJava(UnclaimedActivityRecord.COMPANION)(dsoParty) shouldBe empty
      }
  }

  "A vote request to burn a non-positive amount is rejected" taggedAs (Tags.SpliceDsoGovernance_0_1_32) in {
    implicit env =>
      assertThrowsAndLogsCommandFailures(
        voteToBurn(BigDecimal(0)),
        _.errorMessage should include regex ("400 Bad Request .* must be positive"),
      )
      burnInstructions() shouldBe empty
  }

  "A vote request to burn more than the pool holds is rejected" taggedAs (Tags.SpliceDsoGovernance_0_1_32) in {
    implicit env =>
      setTriggersWithin(triggersToPauseAtStart = poolChangingTriggers) {
        assertThrowsAndLogsCommandFailures(
          voteToBurn(poolTotal() + BigDecimal(15)),
          _.errorMessage should include regex ("400 Bad Request .* does not cover the requested amount"),
        )
      }
      burnInstructions() shouldBe empty
  }
}
