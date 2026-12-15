package org.lfdecentralizedtrust.splice.config

import com.digitalasset.canton.BaseTest
import com.digitalasset.canton.config.CantonConfig
import com.typesafe.config.ConfigFactory
import org.scalatest.wordspec.AsyncWordSpec

import com.digitalasset.canton.crypto.{SignatureFormat, SigningAlgorithmSpec, SigningKeySpec}
import com.digitalasset.nonempty.NonEmpty
import org.lfdecentralizedtrust.splice.sv.config.StaticSynchronizerParametersOverrides
import org.lfdecentralizedtrust.splice.wallet.config.{
  AppRewardBeneficiaryConfig,
  RewardSharingConfig,
}
import com.digitalasset.canton.config.{NonNegativeFiniteDuration, PositiveFiniteDuration}
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.topology.PartyId
import com.digitalasset.canton.version.ProtocolVersion

class SpliceConfigTest extends AsyncWordSpec with BaseTest {
  private implicit val elc: com.digitalasset.canton.logging.ErrorLoggingContext = SpliceConfig.elc
  val config = ConfigFactory.parseFile(
    new java.io.File("apps/app/src/test/resources/simple-topology-1sv.conf")
  )

  "Validator config is rejected when topup interval < pollingInterval" in {
    SpliceConfig.loadAndValidate(config) shouldBe a[Right[?, ?]]
    val overwrite = ConfigFactory.parseString(
      """
      |canton.validator-apps.aliceValidator.domains.global.buy-extra-traffic.target-throughput = 500000
      |canton.validator-apps.aliceValidator.domains.global.buy-extra-traffic.min-topup-interval = 1s
     """.stripMargin
    )
    val buggyConfig = CantonConfig.mergeConfigs(config, Seq(overwrite))
    SpliceConfig.loadAndValidate(buggyConfig).left.value.toString should include(
      "topup interval 1 second must not be smaller than the polling interval 30 seconds"
    )
  }
  "Validator config loads a roll-forward LSU of an extra synchronizer" in {
    val rollForward = ConfigFactory.parseString(
      """
      |canton.validator-apps.aliceValidator.domains.extra = [
      |  {
      |    alias = "splitwell"
      |    url = "http://localhost:27608"
      |    roll-forward-lsu {
      |      new-physical-synchronizer-serial = 2
      |      new-physical-synchronizer-protocol-version = "37"
      |    }
      |  }
      |]
     """.stripMargin
    )
    val loaded =
      SpliceConfig.loadAndValidate(CantonConfig.mergeConfigs(config, Seq(rollForward))).value
    val synchronizer = loaded.validatorsByString("aliceValidator").domains.extra.loneElement
    synchronizer.sequencerUrls shouldBe Seq("http://localhost:27608")
    val rollForwardLsu = synchronizer.rollForwardLsu.value
    rollForwardLsu.newPhysicalSynchronizerSerial.value shouldBe 2
    rollForwardLsu.newPhysicalSynchronizerProtocolVersion shouldBe ProtocolVersion.v37
  }

  "Validator config for the sequencers of an extra synchronizer" should {
    def withExtraSynchronizer(sequencers: String) = CantonConfig.mergeConfigs(
      config,
      Seq(
        ConfigFactory.parseString(
          s"""
          |canton.validator-apps.aliceValidator.domains.extra = [
          |  {
          |    alias = "splitwell"
          |    $sequencers
          |  }
          |]
         """.stripMargin
        )
      ),
    )

    "load several urls" in {
      val loaded = SpliceConfig
        .loadAndValidate(
          withExtraSynchronizer(
            """sequencers.urls = ["http://localhost:5108", "http://localhost:5208"]"""
          )
        )
        .value
      val synchronizer = loaded.validatorsByString("aliceValidator").domains.extra.loneElement
      synchronizer.sequencerUrls shouldBe Seq("http://localhost:5108", "http://localhost:5208")
      synchronizer.sequencers.value.threshold shouldBe None
    }

    "load a threshold" in {
      val loaded = SpliceConfig
        .loadAndValidate(
          withExtraSynchronizer(
            """sequencers {
              |  urls = ["http://localhost:5108", "http://localhost:5208"]
              |  threshold = 2
              |}""".stripMargin
          )
        )
        .value
      val synchronizer = loaded.validatorsByString("aliceValidator").domains.extra.loneElement
      synchronizer.sequencers.value.threshold.value.unwrap shouldBe 2
    }

    Seq(
      (
        "both url and sequencers",
        """url = "http://localhost:5108", sequencers.urls = ["http://localhost:5208"]""",
        "exactly one of `url` and `sequencers` must be set for extra synchronizer splitwell",
      ),
      (
        "neither url nor sequencers",
        "",
        "exactly one of `url` and `sequencers` must be set for extra synchronizer splitwell",
      ),
      (
        "a repeated url",
        """sequencers.urls = ["http://localhost:5108", "http://localhost:5108"]""",
        "`sequencers.urls` must not repeat a url for extra synchronizer splitwell",
      ),
      (
        "a threshold above the number of urls",
        """sequencers { urls = ["http://localhost:5108", "http://localhost:5208"], threshold = 3 }""",
        "Length of `sequencers.urls` should be greater than or equal to `sequencers.threshold` for extra synchronizer splitwell",
      ),
    ).foreach { case (desc, sequencers, expectedError) =>
      s"reject $desc" in {
        SpliceConfig
          .loadAndValidate(withExtraSynchronizer(sequencers))
          .left
          .value
          .toString should include(expectedError)
      }
    }
  }

  "Scan update history pruning is rejected until it can be enabled" in {
    val overwrite = ConfigFactory.parseString(
      """
      |canton.scan-apps.sv1Scan.pruning.update-history.enabled = true
     """.stripMargin
    )
    val buggyConfig = CantonConfig.mergeConfigs(config, Seq(overwrite))
    SpliceConfig.loadAndValidate(buggyConfig).left.value.toString should include(
      "pruning.update-history.enabled cannot be set yet"
    )
  }
  "disableSvValidatorBftSequencerConnection" should {
    "be rejected if svValidator is not true" in {
      val overwrite = ConfigFactory.parseString(
        """
      |canton.validator-apps.aliceValidator.disable-sv-validator-bft-sequencer-connection = true
     """.stripMargin
      )
      val buggyConfig = CantonConfig.mergeConfigs(config, Seq(overwrite))
      SpliceConfig.loadAndValidate(buggyConfig).left.value.toString should include(
        "disableSvValidatorBftSequencerConnection must not be set for non-sv validators"
      )
    }
    "be rejected if sequencer url is not set" in {
      val overwrite = ConfigFactory.parseString(
        """
      |canton.validator-apps.sv1Validator.disable-sv-validator-bft-sequencer-connection = true
     """.stripMargin
      )
      val buggyConfig = CantonConfig.mergeConfigs(config, Seq(overwrite))
      SpliceConfig.loadAndValidate(buggyConfig).left.value.toString should include(
        "disableSvValidatorBftSequencerConnection must be set together with domains.global.url"
      )
    }
    "be rejected if set to false and url is set" in {
      val overwrite = ConfigFactory.parseString(
        """
      |canton.validator-apps.sv1Validator.domains.global.url = "http://example.com"
     """.stripMargin
      )
      val buggyConfig = CantonConfig.mergeConfigs(config, Seq(overwrite))
      SpliceConfig.loadAndValidate(buggyConfig).left.value.toString should include(
        "domains.global.url must not be set for an SV unless disableSvValidatorBftSequencerConnection is also set"
      )
    }
    "be accepted if set to false for non-sv validator and url is set" in {
      val overwrite = ConfigFactory.parseString(
        """
      |canton.validator-apps.aliceValidator.domains.global.url = "http://example.com"
     """.stripMargin
      )
      val buggyConfig = CantonConfig.mergeConfigs(config, Seq(overwrite))
      SpliceConfig.loadAndValidate(buggyConfig) shouldBe a[Right[?, ?]]
    }
    "be accepted if set to true for sv validator and url is set" in {
      val overwrite = ConfigFactory.parseString(
        """
      |canton.validator-apps.sv1Validator.disable-sv-validator-bft-sequencer-connection = true
      |canton.validator-apps.sv1Validator.domains.global.url = "http://example.com"
     """.stripMargin
      )
      val buggyConfig = CantonConfig.mergeConfigs(config, Seq(overwrite))
      SpliceConfig.loadAndValidate(buggyConfig) shouldBe a[Right[?, ?]]
    }
  }

  "loading update history from bulk storage" should {
    "be rejected without bulk storage buckets" in {
      val overwrite = ConfigFactory.parseString(
        """
      |canton.scan-apps.sv1Scan.bulk-storage.update-history-load.enabled = true
     """.stripMargin
      )
      val buggyConfig = CantonConfig.mergeConfigs(config, Seq(overwrite))
      SpliceConfig.loadAndValidate(buggyConfig).left.value.toString should include(
        "update-history-load.enabled needs both the staging and the committed bucket"
      )
    }

    def withBuckets(backfilling: Boolean) = ConfigFactory.parseString(
      s"""
      |canton.scan-apps.sv1Scan.bulk-storage {
      |  staging = ${bucket("staging")}
      |  committed = ${bucket("committed")}
      |  backfilling.enabled = $backfilling
      |  update-history-load.enabled = true
      |}
     """.stripMargin
    )

    def bucket(name: String) =
      s"""{
      |    endpoint = "http://example.com"
      |    region = "us-east-1"
      |    bucket-name = "$name"
      |    access-key-id = "key"
      |    secret-access-key = "secret"
      |  }""".stripMargin

    "be rejected without bulk storage backfilling" in {
      val buggyConfig = CantonConfig.mergeConfigs(config, Seq(withBuckets(backfilling = false)))
      SpliceConfig.loadAndValidate(buggyConfig).left.value.toString should include(
        "update-history-load.enabled needs backfilling.enabled"
      )
    }

    "be accepted with both buckets and bulk storage backfilling" in {
      val goodConfig = CantonConfig.mergeConfigs(config, Seq(withBuckets(backfilling = true)))
      SpliceConfig.loadAndValidate(goodConfig) shouldBe a[Right[?, ?]]
    }
  }

  "rate limiting config" should {

    def perClientIpOf(cfg: SpliceConfig) =
      cfg.scanApps.values.headOption.value.parameters.rateLimiting.global.perClientIp

    "parse the per client IP CIDR overrides" in {
      val overwrite = ConfigFactory.parseString(
        """
          |canton.scan-apps.sv1Scan.parameters.rate-limiting.global.per-client-ip {
          |  enabled = true
          |  limit.rate-per-second = 10
          |  ip-overrides {
          |    "10.0.0.0/8" = { rate-per-second = 100 }
          |    "192.0.2.0/24" = { enabled = false, rate-per-second = 0 }
          |    "10.1.2.3" = { rate-per-second = 200 }
          |    "2001:db8::/32" = { rate-per-second = 300 }
          |    "2001:db8:1::/48" = { enabled = false, rate-per-second = 0 }
          |    "2001:db8:2:3:4:5:6:7" = { rate-per-second = 400 }
          |    "::/0" = { rate-per-second = 500 }
          |  }
          |}
          """.stripMargin
      )
      val loaded =
        SpliceConfig.loadAndValidate(CantonConfig.mergeConfigs(config, Seq(overwrite))).value
      val perClientIp = perClientIpOf(loaded)
      perClientIp.limit.ratePerSecond should be(10d)
      perClientIp.attributeOverrides.keySet should be(
        Set(
          "10.0.0.0/8",
          "192.0.2.0/24",
          "10.1.2.3",
          "2001:db8::/32",
          "2001:db8:1::/48",
          "2001:db8:2:3:4:5:6:7",
          "::/0",
        )
      )
      perClientIp.attributeOverrides("10.0.0.0/8").ratePerSecond should be(100d)
      perClientIp.attributeOverrides("192.0.2.0/24").enabled should be(false)
      perClientIp.attributeOverrides("10.1.2.3").ratePerSecond should be(200d)
      perClientIp.attributeOverrides("2001:db8::/32").ratePerSecond should be(300d)
      perClientIp.attributeOverrides("2001:db8:1::/48").enabled should be(false)
      perClientIp.attributeOverrides("2001:db8:2:3:4:5:6:7").ratePerSecond should be(400d)
      perClientIp.attributeOverrides("::/0").ratePerSecond should be(500d)
    }

    Seq(
      "not-an-ip/8",
      "10.0.0.0/33",
      "10.0.0.256/8",
      "2001:db8::/129",
      "2001:db8:::1/32",
      "not-an-ip/32",
    ).foreach { cidr =>
      s"reject the invalid per client IP CIDR override '$cidr'" in {
        val overwrite = ConfigFactory.parseString(
          s"""
             |canton.scan-apps.sv1Scan.parameters.rate-limiting.rate-limiters.getDsoInfo.per-client-ip {
             |  ip-overrides {
             |    "$cidr" = { rate-per-second = 100 }
             |  }
             |}
          """.stripMargin
        )
        SpliceConfig
          .loadAndValidate(CantonConfig.mergeConfigs(config, Seq(overwrite)))
          .left
          .value
          .toString should include(cidr)
      }
    }

    "reject unknown per client IP keys" in {
      val overwrite = ConfigFactory.parseString(
        """
          |canton.scan-apps.sv1Scan.parameters.rate-limiting.global.per-client-ip {
          |  attribute-overrides {
          |    "10.0.0.0/8" = { rate-per-second = 100 }
          |  }
          |}
          """.stripMargin
      )
      SpliceConfig
        .loadAndValidate(CantonConfig.mergeConfigs(config, Seq(overwrite)))
        .left
        .value
        .toString should include("attribute-overrides")
    }

    "default to no per client IP overrides" in {
      perClientIpOf(SpliceConfig.loadAndValidate(config).value).attributeOverrides should be(empty)
    }
  }

  // Shared helper for RewardSharingConfig tests
  private def mkSharingCfg(percentages: BigDecimal*): RewardSharingConfig.BuiltIn =
    RewardSharingConfig.BuiltIn(
      minTtlAfterSharing = NonNegativeFiniteDuration.ofHours(30),
      beneficiaries = percentages.zipWithIndex.map { case (pct, i) =>
        AppRewardBeneficiaryConfig(
          PartyId.tryFromProtoPrimitive(s"party$i::1220"),
          pct,
        )
      },
    )

  private val provider = PartyId.tryFromProtoPrimitive("provider::1220")

  "RewardSharingConfig.providerRemainder" should {
    Seq(
      ("no beneficiaries", Seq.empty[BigDecimal], BigDecimal(1.0)),
      ("single beneficiary", Seq(BigDecimal(0.3)), BigDecimal(0.7)),
      ("two beneficiaries", Seq(BigDecimal(0.3), BigDecimal(0.2)), BigDecimal(0.5)),
      ("full allocation", Seq(BigDecimal(1.0)), BigDecimal(0.0)),
      ("near-total", Seq(BigDecimal(0.5), BigDecimal(0.49)), BigDecimal(0.01)),
    ).foreach { case (desc, percentages, expected) =>
      s"return $expected for $desc" in {
        mkSharingCfg(percentages*).providerRemainder shouldBe expected
      }
    }
  }

  "RewardSharingConfig.allBeneficiaries" should {
    "include provider with remainder" in {
      val all = mkSharingCfg(BigDecimal(0.3), BigDecimal(0.2)).allBeneficiaries(provider)
      all should have size 3
      all.last.beneficiary shouldBe provider
      all.last.percentage shouldBe BigDecimal(0.5)
    }

    "exclude provider when fully allocated" in {
      val all = mkSharingCfg(BigDecimal(1.0)).allBeneficiaries(provider)
      all should have size 1
      all.headOption.value.beneficiary shouldBe PartyId.tryFromProtoPrimitive("party0::1220")
    }

    "return only provider when no beneficiaries" in {
      val all = mkSharingCfg().allBeneficiaries(provider)
      all should have size 1
      all.headOption.value.beneficiary shouldBe provider
      all.headOption.value.percentage shouldBe BigDecimal(1.0)
    }
  }

  "RewardSharingConfig.allDamlBeneficiaries" should {
    "convert percentages to Daml Decimal scale 10" in {
      val all = mkSharingCfg(BigDecimal(0.3), BigDecimal(0.2)).allDamlBeneficiaries(provider)
      all should have size 3
      all.map(_._2.scale()) shouldBe Seq(10, 10, 10)
    }

    Seq(
      ("two-way split", Seq(BigDecimal(0.3), BigDecimal(0.2))),
      ("three-way split", Seq(BigDecimal(0.33), BigDecimal(0.33), BigDecimal(0.33))),
      ("high precision", Seq(BigDecimal(0.123456789), BigDecimal(0.876543210))),
      ("single beneficiary", Seq(BigDecimal(0.5))),
      ("full allocation", Seq(BigDecimal(1.0))),
      ("no beneficiaries", Seq.empty[BigDecimal]),
    ).foreach { case (desc, percentages) =>
      s"$desc sums to exactly 1.0 at Daml precision" in {
        val all = mkSharingCfg(percentages*).allDamlBeneficiaries(provider)
        val sum = all.map(_._2).foldLeft(java.math.BigDecimal.ZERO)(_.add(_))
        sum.compareTo(java.math.BigDecimal.ONE) shouldBe 0
      }
    }
  }

  "rewardSharingConfigByParty" should {

    def mkHoconConfig(beneficiaries: String): String =
      s"""
        |canton.validator-apps.aliceValidator.reward-sharing-config-by-party = {
        |  "alice::1220abc" = {
        |    type = "built-in"
        |    beneficiaries = [$beneficiaries]
        |    min-ttl-after-sharing = 30h
        |  }
        |}
        """.stripMargin

    def mkBeneficiary(name: String, percentage: String): String =
      s"""{ beneficiary = "$name::1220", percentage = $percentage }"""

    def beneficiariesFromPcts(percentages: String): String =
      percentages
        .split(",")
        .map(_.trim)
        .filter(_.nonEmpty)
        .zipWithIndex
        .map { case (pct, i) => mkBeneficiary(s"party$i", pct) }
        .mkString(", ")

    Seq(
      ("two beneficiaries", "0.3, 0.2"),
      ("single beneficiary", "0.5"),
      ("small percentage", "0.01"),
      ("percentage exactly 1.0", "1.0"),
      ("exact total split", "0.6, 0.4"),
      ("three-way even split", "0.33, 0.33, 0.33"),
      ("high precision", "0.123456789, 0.876543210"),
      ("empty beneficiaries", ""),
    ).foreach { case (desc, percentages) =>
      s"accept $desc ($percentages)" in {
        val overwrite =
          ConfigFactory.parseString(mkHoconConfig(beneficiariesFromPcts(percentages)))
        val validConfig = CantonConfig.mergeConfigs(config, Seq(overwrite))
        SpliceConfig.loadAndValidate(validConfig) shouldBe a[Right[?, ?]]
      }
    }

    Seq(
      ("percentage > 1.0", "1.5", "must be in (0.0, 1.0]"),
      ("percentage = 0", "0.0", "must be in (0.0, 1.0]"),
      ("negative percentage", "-0.1", "must be in (0.0, 1.0]"),
      ("sum > 1.0", "0.6, 0.5", "must sum to at most 1.0"),
    ).foreach { case (desc, percentage, expectedError) =>
      s"reject $desc" in {
        val beneficiaries =
          if (percentage.contains(",")) beneficiariesFromPcts(percentage)
          else mkBeneficiary("charlie", percentage)
        val overwrite = ConfigFactory.parseString(mkHoconConfig(beneficiaries))
        val buggyConfig = CantonConfig.mergeConfigs(config, Seq(overwrite))
        SpliceConfig.loadAndValidate(buggyConfig).left.value.toString should include(expectedError)
      }
    }

    "accept custom batchSize" in {
      val overwrite = ConfigFactory.parseString(
        """
          |canton.validator-apps.aliceValidator.reward-sharing-config-by-party = {
          |  "alice::1220abc" = {
          |    type = "built-in"
          |    beneficiaries = [{ beneficiary = "bob::1220", percentage = 0.4 }]
          |    min-ttl-after-sharing = 30h
          |    batch-size = 50
          |  }
          |}
          """.stripMargin
      )
      val validConfig = CantonConfig.mergeConfigs(config, Seq(overwrite))
      SpliceConfig.loadAndValidate(validConfig) shouldBe a[Right[?, ?]]
    }

    "reject batchSize = 0" in {
      val overwrite = ConfigFactory.parseString(
        """
          |canton.validator-apps.aliceValidator.reward-sharing-config-by-party = {
          |  "alice::1220abc" = {
          |    type = "built-in"
          |    beneficiaries = [{ beneficiary = "bob::1220", percentage = 0.4 }]
          |    min-ttl-after-sharing = 30h
          |    batch-size = 0
          |  }
          |}
          """.stripMargin
      )
      val buggyConfig = CantonConfig.mergeConfigs(config, Seq(overwrite))
      SpliceConfig
        .loadAndValidate(buggyConfig)
        .left
        .value
        .toString should include("batchSize")
    }

    def sharingConfigOf(cfg: SpliceConfig): RewardSharingConfig =
      cfg.validatorApps.values
        .flatMap(_.rewardSharingConfigByParty.get("alice::1220abc"))
        .loneElement

    "accept type = external with no beneficiaries and custom batch size" in {
      val overwrite = ConfigFactory.parseString(
        """
          |canton.validator-apps.aliceValidator.reward-sharing-config-by-party = {
          |  "alice::1220abc" = {
          |    type = "external"
          |    batch-size = 500
          |  }
          |}
          """.stripMargin
      )
      val validConfig = CantonConfig.mergeConfigs(config, Seq(overwrite))
      val loaded = SpliceConfig.loadAndValidate(validConfig).value
      sharingConfigOf(loaded) shouldBe RewardSharingConfig.External(batchSize = 500)
    }

    "accept explicit type = built-in with beneficiaries" in {
      val overwrite = ConfigFactory.parseString(
        """
          |canton.validator-apps.aliceValidator.reward-sharing-config-by-party = {
          |  "alice::1220abc" = {
          |    type = "built-in"
          |    beneficiaries = [{ beneficiary = "bob::1220", percentage = 0.4 }]
          |    min-ttl-after-sharing = 30h
          |  }
          |}
          """.stripMargin
      )
      val validConfig = CantonConfig.mergeConfigs(config, Seq(overwrite))
      val loaded = SpliceConfig.loadAndValidate(validConfig).value
      sharingConfigOf(loaded) shouldBe a[RewardSharingConfig.BuiltIn]
    }

    "reject type = external, with beneficiaries" in {
      val overwrite = ConfigFactory.parseString(
        """
          |canton.validator-apps.aliceValidator.reward-sharing-config-by-party = {
          |  "alice::1220abc" = {
          |    type = "external"
          |    beneficiaries = [{ beneficiary = "bob::1220", percentage = 0.4 }]
          |  }
          |}
          """.stripMargin
      )
      val validConfig = CantonConfig.mergeConfigs(config, Seq(overwrite))
      SpliceConfig.loadAndValidate(validConfig) shouldBe a[Left[?, ?]]
    }

    "reject an invalid type value" in {
      val overwrite = ConfigFactory.parseString(
        """
          |canton.validator-apps.aliceValidator.reward-sharing-config-by-party = {
          |  "alice::1220abc" = {
          |    type = "bogus"
          |  }
          |}
          """.stripMargin
      )
      val buggyConfig = CantonConfig.mergeConfigs(config, Seq(overwrite))
      SpliceConfig.loadAndValidate(buggyConfig) shouldBe a[Left[?, ?]]
    }

    "default to built-in when type is omitted (legacy config shape)" in {
      val overwrite = ConfigFactory.parseString(
        """
          |canton.validator-apps.aliceValidator.reward-sharing-config-by-party = {
          |  "alice::1220abc" = {
          |    beneficiaries = [{ beneficiary = "bob::1220", percentage = 0.4 }]
          |    min-ttl-after-sharing = 30h
          |  }
          |}
      """.stripMargin
      )
      val loaded =
        SpliceConfig.loadAndValidate(CantonConfig.mergeConfigs(config, Seq(overwrite))).value
      sharingConfigOf(loaded) shouldBe a[RewardSharingConfig.BuiltIn]
    }
  }

  "Sync operator config" should {
    "load from the sync operator topology" in {
      val syncOperatorTopology = ConfigFactory.parseFile(
        new java.io.File("apps/app/src/test/resources/sync-operator-topology.conf")
      )
      val loaded =
        SpliceConfig
          .loadAndValidate(CantonConfig.mergeConfigs(config, Seq(syncOperatorTopology)))
          .value
      val syncOperator = loaded.syncOperatorsByString("syncOperator")
      syncOperator.synchronizerNodes.current.sequencer.adminApi.port.unwrap shouldBe 5709
      syncOperator.adminApi.port.unwrap shouldBe 5116
      syncOperator.trafficControl.readVsWriteScalingFactor.value shouldBe 4
      syncOperator.trafficControl.setBalanceRequestSubmissionWindowSize shouldBe
        PositiveFiniteDuration.ofMinutes(2)
      syncOperator.trafficControl.baseEventCost.value shouldBe 0
      syncOperator.synchronizerNodes.successor shouldBe None
      syncOperator.lsu shouldBe None
      syncOperator.sequencerPruning shouldBe None
    }

    "load sequencer pruning" in {
      val syncOperatorTopology = ConfigFactory.parseFile(
        new java.io.File("apps/app/src/test/resources/sync-operator-topology.conf")
      )
      val pruning = ConfigFactory.parseString(
        """
          |canton.sync-operator-apps.syncOperator.sequencer-pruning {
          |  pruning-interval = "1h"
          |  retention-period = "30d"
          |}
          """.stripMargin
      )
      val loaded =
        SpliceConfig
          .loadAndValidate(CantonConfig.mergeConfigs(config, Seq(syncOperatorTopology, pruning)))
          .value
      val sequencerPruning = loaded.syncOperatorsByString("syncOperator").sequencerPruning.value
      sequencerPruning.pruningInterval shouldBe NonNegativeFiniteDuration.ofHours(1)
      sequencerPruning.retentionPeriod shouldBe NonNegativeFiniteDuration.ofDays(30)
    }

    "load a scheduled upgrade and its successor node" in {
      val syncOperatorTopology = ConfigFactory.parseFile(
        new java.io.File("apps/app/src/test/resources/sync-operator-topology.conf")
      )
      val upgrade = ConfigFactory.parseString(
        """
          |canton.sync-operator-apps.syncOperator {
          |  synchronizer-nodes.successor {
          |    sequencer.admin-api.port = 5809
          |    mediator.admin-api.port = 5807
          |  }
          |  lsu {
          |    topology-freeze-time = { type = "timestamp", time = "2026-12-01T00:00:00Z" }
          |    upgrade-time = { type = "timestamp", time = "2026-12-01T01:00:00Z" }
          |    new-physical-synchronizer-serial = 1
          |    new-physical-synchronizer-protocol-version = "37"
          |  }
          |  lsu-dump-path = "/tmp/sync-operator-lsu"
          |}
          """.stripMargin
      )
      val loaded =
        SpliceConfig
          .loadAndValidate(CantonConfig.mergeConfigs(config, Seq(syncOperatorTopology, upgrade)))
          .value
      val syncOperator = loaded.syncOperatorsByString("syncOperator")
      val successor = syncOperator.synchronizerNodes.successor.value
      successor.sequencer.adminApi.port.unwrap shouldBe 5809
      successor.mediator.value.adminApi.port.unwrap shouldBe 5807
      val lsu = syncOperator.lsu.value
      lsu.topologyFreezeTime.getTimestamp() shouldBe
        CantonTimestamp.assertFromString("2026-12-01T00:00:00Z")
      lsu.upgradeTime.getTimestamp() shouldBe
        CantonTimestamp.assertFromString("2026-12-01T01:00:00Z")
      lsu.newPhysicalSynchronizerSerial.value shouldBe 1
      lsu.newPhysicalSynchronizerProtocolVersion shouldBe ProtocolVersion.v37
      syncOperator.lsuDumpPath.value shouldBe java.nio.file.Paths.get("/tmp/sync-operator-lsu")
    }

    "reject a scheduled upgrade without a successor node" in {
      val syncOperatorTopology = ConfigFactory.parseFile(
        new java.io.File("apps/app/src/test/resources/sync-operator-topology.conf")
      )
      val upgrade = ConfigFactory.parseString(
        """
          |canton.sync-operator-apps.syncOperator.lsu {
          |  topology-freeze-time = { type = "timestamp", time = "2026-12-01T00:00:00Z" }
          |  upgrade-time = { type = "timestamp", time = "2026-12-01T01:00:00Z" }
          |  new-physical-synchronizer-serial = 1
          |  new-physical-synchronizer-protocol-version = "37"
          |}
          """.stripMargin
      )
      val buggyConfig = CantonConfig.mergeConfigs(config, Seq(syncOperatorTopology, upgrade))
      SpliceConfig.loadAndValidate(buggyConfig).left.value.toString should include(
        "If lsu is configured, synchronizer-nodes.successor must be configured"
      )
    }

    "reject a successor node without an lsu dump path" in {
      val syncOperatorTopology = ConfigFactory.parseFile(
        new java.io.File("apps/app/src/test/resources/sync-operator-topology.conf")
      )
      val successor = ConfigFactory.parseString(
        """
          |canton.sync-operator-apps.syncOperator.synchronizer-nodes.successor {
          |  sequencer.admin-api.port = 5809
          |  mediator.admin-api.port = 5807
          |}
          """.stripMargin
      )
      val buggyConfig = CantonConfig.mergeConfigs(config, Seq(syncOperatorTopology, successor))
      SpliceConfig.loadAndValidate(buggyConfig).left.value.toString should include(
        "If synchronizer-nodes.successor is configured, lsu-dump-path must be configured"
      )
    }

    "load a roll-forward LSU and its legacy node" in {
      val syncOperatorTopology = ConfigFactory.parseFile(
        new java.io.File("apps/app/src/test/resources/sync-operator-topology.conf")
      )
      val rollForward = ConfigFactory.parseString(
        """
          |canton.sync-operator-apps.syncOperator {
          |  synchronizer-nodes.legacy {
          |    sequencer.admin-api.port = 5809
          |    mediator.admin-api.port = 5807
          |  }
          |  roll-forward-lsu {
          |    new-physical-synchronizer-serial = 2
          |    new-physical-synchronizer-protocol-version = "37"
          |    export-times {
          |      topology-export-time = { type = "timestamp", time = "2026-12-01T00:00:00Z" }
          |      traffic-export-time = { type = "timestamp", time = "2026-12-01T01:00:00Z" }
          |    }
          |  }
          |  lsu-dump-path = "/tmp/sync-operator-lsu"
          |}
          """.stripMargin
      )
      val loaded =
        SpliceConfig
          .loadAndValidate(
            CantonConfig.mergeConfigs(config, Seq(syncOperatorTopology, rollForward))
          )
          .value
      val syncOperator = loaded.syncOperatorsByString("syncOperator")
      val legacy = syncOperator.synchronizerNodes.legacy.value
      legacy.sequencer.adminApi.port.unwrap shouldBe 5809
      legacy.mediator.value.adminApi.port.unwrap shouldBe 5807
      val rollForwardLsu = syncOperator.rollForwardLsu.value
      rollForwardLsu.newPhysicalSynchronizerSerial.value shouldBe 2
      rollForwardLsu.newPhysicalSynchronizerProtocolVersion shouldBe ProtocolVersion.v37
      val exportTimes = rollForwardLsu.exportTimes.value
      exportTimes.topologyExportTime.getTimestamp() shouldBe
        CantonTimestamp.assertFromString("2026-12-01T00:00:00Z")
      exportTimes.trafficExportTime.getTimestamp() shouldBe
        CantonTimestamp.assertFromString("2026-12-01T01:00:00Z")
    }

    "reject a roll-forward LSU without a legacy node" in {
      val syncOperatorTopology = ConfigFactory.parseFile(
        new java.io.File("apps/app/src/test/resources/sync-operator-topology.conf")
      )
      val rollForward = ConfigFactory.parseString(
        """
          |canton.sync-operator-apps.syncOperator {
          |  roll-forward-lsu {
          |    new-physical-synchronizer-serial = 2
          |    new-physical-synchronizer-protocol-version = "37"
          |  }
          |  lsu-dump-path = "/tmp/sync-operator-lsu"
          |}
          """.stripMargin
      )
      val buggyConfig = CantonConfig.mergeConfigs(config, Seq(syncOperatorTopology, rollForward))
      SpliceConfig.loadAndValidate(buggyConfig).left.value.toString should include(
        "If roll-forward-lsu is configured, synchronizer-nodes.legacy must be configured"
      )
    }

    "reject a roll-forward LSU without an lsu dump path" in {
      val syncOperatorTopology = ConfigFactory.parseFile(
        new java.io.File("apps/app/src/test/resources/sync-operator-topology.conf")
      )
      val rollForward = ConfigFactory.parseString(
        """
          |canton.sync-operator-apps.syncOperator {
          |  synchronizer-nodes.legacy {
          |    sequencer.admin-api.port = 5809
          |    mediator.admin-api.port = 5807
          |  }
          |  roll-forward-lsu {
          |    new-physical-synchronizer-serial = 2
          |    new-physical-synchronizer-protocol-version = "37"
          |  }
          |}
          """.stripMargin
      )
      val buggyConfig = CantonConfig.mergeConfigs(config, Seq(syncOperatorTopology, rollForward))
      SpliceConfig.loadAndValidate(buggyConfig).left.value.toString should include(
        "If roll-forward-lsu is configured, lsu-dump-path must be configured"
      )
    }
  }

  "additionalUnavailablePartiesErrorIds" should {
    def errorIdsOf(cfg: SpliceConfig) =
      cfg.svApps.values.headOption.value.additionalUnavailablePartiesErrorIds

    "default to empty" in {
      errorIdsOf(SpliceConfig.loadAndValidate(config).value) shouldBe empty
    }

    "be parsed from the sv app config" in {
      val overwrite = ConfigFactory.parseString(
        """
          |canton.sv-apps.sv1.additional-unavailable-parties-error-ids = ["INVALID_PRESCRIBED_SYNCHRONIZER_ID", "OTHER_ERROR"]
          """.stripMargin
      )
      val loaded =
        SpliceConfig.loadAndValidate(CantonConfig.mergeConfigs(config, Seq(overwrite))).value
      errorIdsOf(loaded) shouldBe Set("INVALID_PRESCRIBED_SYNCHRONIZER_ID", "OTHER_ERROR")
    }
  }

  "static-parameters-overrides" should {
    def withOverrides(overrides: String) =
      SpliceConfig.loadAndValidate(
        CantonConfig.mergeConfigs(
          config,
          Seq(
            ConfigFactory.parseString(
              s"canton.sv-apps.sv1.local-synchronizer-nodes.current.static-parameters-overrides { $overrides }"
            )
          ),
        )
      )

    "default to no overrides" in {
      SpliceConfig
        .loadAndValidate(config)
        .value
        .svApps
        .values
        .headOption
        .value
        .localSynchronizerNodes
        .current
        .staticParametersOverrides shouldBe StaticSynchronizerParametersOverrides()
    }

    "be parsed" in {
      withOverrides(
        """
          |required-signing-algorithm-specs = [ed-25519, ec-dsa-sha-256]
          |required-signing-key-specs = [ec-curve-25519, ec-p-256]
          |required-signature-formats = [der, concat]
          |enable-transparency-checks = true
          |""".stripMargin
      ).value.svApps.values.headOption.value.localSynchronizerNodes.current.staticParametersOverrides shouldBe
        StaticSynchronizerParametersOverrides(
          requiredSigningAlgorithmSpecs = Some(
            NonEmpty(
              Set,
              SigningAlgorithmSpec.Ed25519: SigningAlgorithmSpec,
              SigningAlgorithmSpec.EcDsaSha256,
            )
          ),
          requiredSigningKeySpecs =
            Some(NonEmpty(Set, SigningKeySpec.EcCurve25519: SigningKeySpec, SigningKeySpec.EcP256)),
          requiredSignatureFormats =
            Some(NonEmpty(Set, SignatureFormat.Der: SignatureFormat, SignatureFormat.Concat)),
          enableTransparencyChecks = Some(true),
        )
    }

    "reject schemes the crypto provider does not allow" in {
      withOverrides("required-crypto-key-formats = [symbolic]").left.value.toString should include(
        "required-crypto-key-formats contains Symbolic"
      )
    }

    "reject unknown keys" in {
      withOverrides("required-signing-key-spec = [ec-curve-25519]") shouldBe a[Left[?, ?]]
    }

    "reject empty lists" in {
      withOverrides("required-hash-algorithms = []") shouldBe a[Left[?, ?]]
    }

    "be written" in {
      val writers = new SpliceConfig.ConfigWriters(confidential = false)
      import writers.*
      pureconfig
        .ConfigWriter[StaticSynchronizerParametersOverrides]
        .to(
          StaticSynchronizerParametersOverrides(
            requiredSigningKeySpecs =
              Some(NonEmpty(Set, SigningKeySpec.EcCurve25519: SigningKeySpec))
          )
        )
        .render() should include("ec-curve-25519")
    }
  }
}
