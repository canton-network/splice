package org.lfdecentralizedtrust.splice.integration.tests

import org.lfdecentralizedtrust.splice.codegen.java.splice.amulet.UnclaimedReward
import org.lfdecentralizedtrust.splice.codegen.java.splice.dso.instruction.UnclaimedRewardsBurnInstruction
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.actionrequiringconfirmation.ARC_DsoRules
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.dsorules_actionrequiringconfirmation.SRARC_CreateUnclaimedRewardsBurnInstruction
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.DsoRules_CreateUnclaimedRewardsBurnInstruction
import org.lfdecentralizedtrust.splice.integration.EnvironmentDefinition
import org.lfdecentralizedtrust.splice.integration.tests.SpliceTests.{
  IntegrationTest,
  SpliceTestConsoleEnvironment,
}
import org.lfdecentralizedtrust.splice.sv.automation.delegatebased.{
  ExpiredUnclaimedRewardsBurnInstructionTrigger,
  MergeUnclaimedRewardsTrigger,
}
import com.digitalasset.canton.logging.SuppressionRule
import org.slf4j.event.Level
import org.lfdecentralizedtrust.splice.util.{TimeTestUtil, TriggerTestUtil, WalletTestUtil}

import java.time.Duration

@org.lfdecentralizedtrust.splice.util.scalatesttags.SpliceDsoGovernance_0_1_32
class UnclaimedRewardsBurnExpiryTimeBasedIntegrationTest
    extends IntegrationTest
    with WalletTestUtil
    with TimeTestUtil
    with TriggerTestUtil {

  override def environmentDefinition: SpliceEnvironmentDefinition =
    EnvironmentDefinition
      .simpleTopology1SvWithSimTime(this.getClass.getSimpleName)

  private def poolRewards()(implicit
      env: SpliceTestConsoleEnvironment
  ): Map[UnclaimedReward.ContractId, BigDecimal] =
    sv1Backend.participantClient.ledger_api_extensions.acs
      .filterJava(UnclaimedReward.COMPANION)(dsoParty)
      .map(r => r.id -> BigDecimal(r.data.amount))
      .toMap

  private def burnInstructions()(implicit env: SpliceTestConsoleEnvironment) =
    sv1Backend.participantClient.ledger_api_extensions.acs
      .filterJava(UnclaimedRewardsBurnInstruction.COMPANION)(dsoParty)

  "An UnclaimedRewardsBurnInstruction gets expired without burning" in { implicit env =>
    val sv1Party = sv1Backend.getDsoInfo().svParty
    setTriggersWithin(triggersToPauseAtStart =
      Seq(sv1Backend.dsoDelegateBasedAutomation.trigger[MergeUnclaimedRewardsTrigger])
    ) {
      createUnclaimedReward(
        sv1ValidatorBackend.participantClientWithAdminToken,
        sv1WalletClient.config.ledgerApiUser,
        BigDecimal(12),
      )
      val initialRewards = eventually() {
        val rewards = poolRewards()
        rewards should not be empty
        rewards
      }
      val amountToBurn = initialRewards.values.sum + BigDecimal(1000)

      val (_, instruction) = actAndCheck(
        "Vote to burn more than the pool holds",
        sv1Backend.createVoteRequest(
          sv1Party.toProtoPrimitive,
          new ARC_DsoRules(
            new SRARC_CreateUnclaimedRewardsBurnInstruction(
              new DsoRules_CreateUnclaimedRewardsBurnInstruction(
                amountToBurn.bigDecimal,
                "escrowed SV missed milestone 1",
              )
            )
          ),
          "url",
          "escrowed SV missed milestone 1",
          sv1Backend.getDsoInfo().dsoRules.payload.config.voteRequestTimeout,
          None,
        ),
      )(
        "the burn instruction waits because the pool is short",
        _ => {
          poolRewards() shouldBe initialRewards
          burnInstructions().loneElement
        },
      )

      loggerFactory.assertEventuallyLogsSeq(
        SuppressionRule.forLogger[ExpiredUnclaimedRewardsBurnInstructionTrigger] &&
          SuppressionRule.LevelAndAbove(Level.WARN)
      )(
        actAndCheck(
          "Advance time past the instruction's expiry", {
            advanceTime(
              Duration
                .between(getLedgerTime.toInstant, instruction.data.expiresAt)
                .plusSeconds(1)
            )
            advanceTime(Duration.ofSeconds(5))
          },
        )(
          "SV automation archives the expired instruction without burning from the pool",
          _ => {
            burnInstructions() shouldBe empty
            poolRewards().keySet should contain allElementsOf initialRewards.keySet
          },
        ),
        logs => {
          logs should not be empty
          forAll(logs)(_.message should include("expired without burning"))
        },
      )
    }
  }
}
