package org.lfdecentralizedtrust.splice.util

import cats.data.NonEmptyList
import com.digitalasset.canton.BaseTest
import com.digitalasset.canton.topology.PartyId
import io.circe.syntax.*
import org.lfdecentralizedtrust.splice.codegen.java.da.time.types.RelTime
import org.lfdecentralizedtrust.splice.codegen.java.splice.amulet.LockedAmulet
import org.lfdecentralizedtrust.splice.codegen.java.splice.governancelock as gl
import org.scalatest.wordspec.AnyWordSpec

import java.time.Instant
import java.util.Optional
import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*

class GovernanceLockUtilTest extends AnyWordSpec with BaseTest {
  private val glu = GovernanceLockUtil

  private val provider = "provider::1220aaaa"
  private val dso = "dso::1220dddd"
  private val owner = "owner::1220bbbb"
  private val targetOwner = "target::1220cccc"
  private val alice = "alice::1220alice"
  private val bob = "bob::1220bob"
  private val charlie = "charlie::1220charlie"
  private val dave = "dave::1220dave"
  private val featuredApp = new gl.governancelockkind.GLK_FeaturedApp(provider)
  private val provisionalFeaturedApp =
    new gl.governancelockkind.GLK_ProvisionalFeaturedApp(provider)
  private val superValidator = new gl.governancelockkind.GLK_SuperValidatorRightsOwner("sv1")

  private def controllers(
      cs: Option[Seq[Seq[String]]]
  ): Optional[gl.controllers.ControllersSpecification] =
    cs.map(cs => new gl.controllers.ControllersSpecification(cs.map(_.asJava).asJava)).toJava

  private def fullSpec(
      kind: gl.GovernanceLockKind,
      unlockControllers: Option[Seq[Seq[String]]],
      substitutionControllers: Option[Seq[Seq[String]]],
      vestingControllers: Option[Seq[Seq[String]]],
  ): gl.FullLockSpecification =
    new gl.FullLockSpecification(
      kind,
      (unlockControllers, substitutionControllers, vestingControllers) match {
        case (None, None, None) => Optional.empty()
        case _ =>
          Optional.of(
            new gl.controllers.GovernanceLockControllers(
              controllers(unlockControllers),
              controllers(substitutionControllers),
              controllers(vestingControllers),
            )
          )
      },
    )

  private def vestingSpec(
      kind: gl.GovernanceLockKind,
      vestingControllers: Option[Seq[Seq[String]]],
  ): gl.VestingLockSpecification =
    new gl.VestingLockSpecification(
      kind,
      new RelTime(1_000_000),
      Instant.EPOCH,
      controllers(vestingControllers),
    )

  private def spec(
      kind: gl.GovernanceLockKind,
      vesting: Boolean,
      unlockControllers: Option[Seq[Seq[String]]],
      substitutionControllers: Option[Seq[Seq[String]]],
      vestingControllers: Option[Seq[Seq[String]]],
  ): gl.GovernanceLockSpecification =
    if (vesting)
      new gl.governancelockspecification.GLS_VestingLock(vestingSpec(kind, vestingControllers))
    else
      new gl.governancelockspecification.GLS_FullLock(
        fullSpec(kind, unlockControllers, substitutionControllers, vestingControllers)
      )

  "specificationTypeAndSubject" should {
    "encode every kind of full lock" in {
      glu.specificationTypeAndSubject(spec(featuredApp, false, None, None, None)) shouldBe
        (glu.StoreTypeAndKind(glu.StoreType.Full, glu.StoreKind.FeaturedApp), provider)
      glu.specificationTypeAndSubject(
        spec(provisionalFeaturedApp, false, None, None, None)
      ) shouldBe
        (glu.StoreTypeAndKind(glu.StoreType.Full, glu.StoreKind.ProvisionalFeaturedApp), provider)
      glu.specificationTypeAndSubject(spec(superValidator, false, None, None, None)) shouldBe
        (glu.StoreTypeAndKind(glu.StoreType.Full, glu.StoreKind.SuperValidator), "sv1")
    }

    "encode every kind of vesting lock" in {
      glu.specificationTypeAndSubject(spec(featuredApp, true, None, None, None)) shouldBe
        (glu.StoreTypeAndKind(glu.StoreType.Vesting, glu.StoreKind.FeaturedApp), provider)
      glu.specificationTypeAndSubject(spec(provisionalFeaturedApp, true, None, None, None)) shouldBe
        (glu.StoreTypeAndKind(
          glu.StoreType.Vesting,
          glu.StoreKind.ProvisionalFeaturedApp,
        ), provider)
      glu.specificationTypeAndSubject(spec(superValidator, true, None, None, None)) shouldBe
        (glu.StoreTypeAndKind(glu.StoreType.Vesting, glu.StoreKind.SuperValidator), "sv1")
    }
  }

  private def lock(
      kind: gl.GovernanceLockKind,
      vesting: Boolean,
      lockOwner: String,
      unlockControllers: Option[Seq[Seq[String]]],
      substitutionControllers: Option[Seq[Seq[String]]],
      vestingControllers: Option[Seq[Seq[String]]],
      featuredAppProviderIsObserver: Option[Boolean],
  ): gl.GovernanceLock =
    new gl.GovernanceLock(
      dso,
      lockOwner,
      new java.math.BigDecimal(10),
      new LockedAmulet.ContractId("cid"),
      spec(kind, vesting, unlockControllers, substitutionControllers, vestingControllers),
      Optional.empty(),
      Instant.EPOCH,
      featuredAppProviderIsObserver.map(Boolean.box).toJava,
    )

  private def substitution(
      kind: gl.GovernanceLockKind,
      vesting: Boolean,
      owner: String,
      proposers: Option[NonEmptyList[String]],
      unlockControllers: Option[Seq[Seq[String]]],
      substitutionControllers: Option[Seq[Seq[String]]],
      vestingControllers: Option[Seq[Seq[String]]],
  ): gl.substitution.GovernanceLockSubstitution =
    new gl.substitution.GovernanceLockSubstitution(
      new gl.GovernanceLockKey(
        dso,
        targetOwner,
        spec(kind, vesting, unlockControllers, substitutionControllers, vestingControllers),
      ),
      owner,
      new java.math.BigDecimal(10),
      Optional.empty(),
      Instant.EPOCH,
      Instant.EPOCH,
      Optional.empty(),
      proposers.map(_.toList.asJava).toJava,
      Optional.empty(),
      Optional.empty(),
    )

  private def transfer(
      kind: gl.GovernanceLockKind,
      vesting: Boolean,
      receiver: String,
      proposers: List[String],
      unlockControllers: Option[Seq[Seq[String]]],
      substitutionControllers: Option[Seq[Seq[String]]],
      vestingControllers: Option[Seq[Seq[String]]],
  ): gl.transfer.GovernanceLockTransfer =
    new gl.transfer.GovernanceLockTransfer(
      new gl.GovernanceLockKey(
        dso,
        owner,
        spec(kind, vesting, unlockControllers, substitutionControllers, vestingControllers),
      ),
      receiver,
      new java.math.BigDecimal(10),
      Instant.EPOCH,
      Instant.EPOCH,
      if (proposers.nonEmpty) Optional.of(proposers.asJava) else Optional.empty(),
      Optional.empty(),
      Optional.empty(),
      Optional.empty(),
    )

  private def unlock(
      kind: gl.GovernanceLockKind,
      proposers: List[String],
      unlockControllers: Option[Seq[Seq[String]]],
  ): gl.unlock.UnlockProposal =
    new gl.unlock.UnlockProposal(
      new gl.unlock.UnlockProposalSpecification(
        dso,
        owner,
        fullSpec(kind, unlockControllers, None, None),
        new java.math.BigDecimal(10),
        Instant.EPOCH,
      ),
      proposers.asJava,
      Map.empty.asJava,
      Instant.EPOCH,
      Instant.EPOCH,
      Optional.empty(),
    )

  private def withdraw(
      kind: gl.GovernanceLockKind,
      proposers: List[String],
      vestingControllers: Option[Seq[Seq[String]]],
  ): gl.withdraw.WithdrawVestedFundsProposal =
    new gl.withdraw.WithdrawVestedFundsProposal(
      new gl.withdraw.WithdrawVestedFundsSpecification(
        dso,
        owner,
        vestingSpec(kind, vestingControllers),
        Instant.EPOCH,
      ),
      proposers.asJava,
      Map.empty.asJava,
      Instant.EPOCH,
      Instant.EPOCH,
      Optional.empty(),
    )

  private val customControllers: (
      Option[Seq[Seq[String]]],
      Option[Seq[Seq[String]]],
      Option[Seq[Seq[String]]],
  ) = (Some(Seq(Seq(alice, bob))), Some(Seq(Seq(bob, charlie))), Some(Seq(Seq(charlie, dave))))

  private def getControllers(controllers: Option[Seq[Seq[String]]]): Seq[String] =
    controllers.fold(Seq.empty[String])(_.flatten)

  "governanceLockInformees lists and deduplicates the correct parties" in {
    Seq((None, None, None), customControllers).foreach {
      case (unlockControllers, substitutionControllers, vestingControllers) =>
        def expectedCustomControllers(vesting: Boolean): Seq[String] =
          if (vesting) getControllers(vestingControllers)
          else
            getControllers(unlockControllers) ++
              getControllers(substitutionControllers) ++
              getControllers(vestingControllers)

        Seq(owner, provider).foreach { owner =>
          Seq(true, false).foreach { sv =>
            Seq(None, Some(true), Some(false)).foreach { featuredAppProviderIsObserver =>
              val (kind, expectedProvider) = (sv, featuredAppProviderIsObserver) match {
                case (true, _) => (superValidator, None)
                case (false, Some(false)) => (featuredApp, None)
                case (false, None | Some(true)) => (featuredApp, Some(provider))
              }

              Seq(true, false).foreach { vesting =>
                withClue(s"owner: $owner, sv: $sv, vesting: $vesting") {
                  glu.governanceLockInformees(
                    lock(
                      kind,
                      vesting,
                      owner,
                      unlockControllers,
                      substitutionControllers,
                      vestingControllers,
                      featuredAppProviderIsObserver,
                    )
                  ) shouldBe
                    (Seq(owner) ++ expectedProvider ++ expectedCustomControllers(vesting)).distinct
                }
              }
            }
          }
        }
    }
  }

  "substitutionInformees lists and deduplicates the correct parties" in {
    Seq((None, None, None), customControllers).foreach {
      case (unlockControllers, substitutionControllers, vestingControllers) =>
        def expectedCustomControllers(vesting: Boolean): Seq[String] =
          if (vesting) getControllers(vestingControllers)
          else getControllers(substitutionControllers)

        Seq(
          None,
          Some(NonEmptyList.one(owner)),
          Some(NonEmptyList.one(targetOwner)),
          Some(NonEmptyList.of(owner, targetOwner, alice, bob, charlie)),
        ).foreach { proposers =>
          Seq(true, false).foreach { sv =>
            val (kind, expectedProvider) = (sv, proposers) match {
              case (true, _) => (superValidator, None)
              case (false, Some(_)) => (featuredApp, None)
              case (false, None) => (featuredApp, Some(provider))
            }

            Seq(true, false).foreach { vesting =>
              withClue(s"proposers: $proposers, sv: $sv, vesting: $vesting") {
                glu.substitutionInformees(
                  substitution(
                    kind,
                    vesting,
                    owner,
                    proposers,
                    unlockControllers,
                    substitutionControllers,
                    vestingControllers,
                  )
                ) shouldBe
                  (Seq(owner, targetOwner) ++
                    expectedProvider ++
                    proposers.fold(List.empty[String])(_.toList) ++
                    expectedCustomControllers(vesting)).distinct
              }
            }
          }
        }
    }
  }

  "transferInformees lists and deduplicates the correct parties" in {
    Seq((None, None, None), customControllers).foreach {
      case (unlockControllers, substitutionControllers, vestingControllers) =>
        def expectedCustomControllers(vesting: Boolean): Seq[String] =
          if (vesting) getControllers(vestingControllers)
          else getControllers(substitutionControllers)

        Seq(targetOwner, alice).foreach { receiver =>
          Seq(
            List.empty[String],
            List(receiver),
            List(receiver, alice, bob, charlie),
          ).foreach { proposers =>
            Seq(true, false).foreach { sv =>
              val kind = if (sv) superValidator else featuredApp

              Seq(true, false).foreach { vesting =>
                withClue(
                  s"receiver: $receiver, proposers: $proposers, sv: $sv, vesting: $vesting"
                ) {
                  glu.transferInformees(
                    transfer(
                      kind,
                      vesting,
                      receiver,
                      proposers,
                      unlockControllers,
                      substitutionControllers,
                      vestingControllers,
                    )
                  ) shouldBe
                    (Seq(owner, receiver) ++ proposers ++ expectedCustomControllers(
                      vesting
                    )).distinct
                }
              }
            }
          }
        }
    }
  }

  "unlockInformees lists and deduplicates the correct parties" in {
    Seq(None, customControllers._1).foreach { unlockControllers =>
      val expectedCustomControllers = getControllers(unlockControllers)

      Seq(owner, charlie).foreach { proposer =>
        Seq(true, false).foreach { sv =>
          val kind = if (sv) superValidator else featuredApp

          withClue(s"proposer: $proposer, sv: $sv") {
            glu.unlockInformees(unlock(kind, List(proposer), unlockControllers)) shouldBe
              (Seq(owner, proposer) ++ expectedCustomControllers).distinct
          }
        }
      }
    }
  }

  "withdrawInformees lists and deduplicates the correct parties" in {
    Seq(None, customControllers._1).foreach { vestingControllers =>
      val expectedCustomControllers = getControllers(vestingControllers)

      Seq(owner, bob).foreach { proposer =>
        Seq(true, false).foreach { sv =>
          val kind = if (sv) superValidator else featuredApp

          withClue(s"proposer: $proposer, sv: $sv") {
            glu.withdrawInformees(withdraw(kind, List(proposer), vestingControllers)) shouldBe
              (Seq(owner, proposer) ++ expectedCustomControllers).distinct
          }
        }
      }
    }
  }

  "Memo.parseTarget" should {
    import glu.Memo.*

    val dsoParty = PartyId.tryFromProtoPrimitive(dso)
    val senderParty = PartyId.tryFromProtoPrimitive(owner)

    def memo(fields: Seq[(String, String)]): String =
      glu.memoPrefix + fields.map { case (k, v) => s"$k=$v" }.mkString("&")

    def parse(fields: Seq[(String, String)]): Either[String, Option[gl.GovernanceLockKey]] =
      parseTarget(dsoParty, senderParty, memo(fields))

    def json(cs: Seq[Seq[String]]): String = cs.asJson.noSpaces

    def without(fields: Seq[(String, String)], key: String): Seq[(String, String)] =
      fields.filterNot(_._1 == key)

    def updated(fields: Seq[(String, String)], key: String, value: String): Seq[(String, String)] =
      without(fields, key) :+ (key -> value)

    def key(lockOwner: String, specification: gl.GovernanceLockSpecification) =
      new gl.GovernanceLockKey(dso, lockOwner, specification)

    // Controllers are given unsorted and with duplicates to test that they are normalized
    def fullLockFields(
        kind: glu.LockKind,
        subject: String,
        unlockControllers: Option[Seq[Seq[String]]],
        substitutionControllers: Option[Seq[Seq[String]]],
        vestingControllers: Option[Seq[Seq[String]]],
    ): Seq[(String, String)] =
      Seq(lockKindKey -> kind.kind, lockSubjectKey -> subject) ++
        unlockControllers.map(cs => (unlockControllersKey, json(cs))) ++
        substitutionControllers.map(cs => (substitutionControllersKey, json(cs))) ++
        vestingControllers.map(cs => (vestingControllersKey, json(cs)))

    def vestingLockFields(
        kind: glu.LockKind,
        subject: String,
        vestingControllers: Option[Seq[Seq[String]]],
    ): Seq[(String, String)] =
      Seq(
        lockStatusKey -> glu.LockStatus.Vesting.status,
        lockKindKey -> kind.kind,
        lockSubjectKey -> subject,
        vestingDurationKey -> "1000000",
        vestingEndTimeKey -> "0",
      ) ++ vestingControllers.map(cs => (vestingControllersKey, json(cs)))

    "parse a create-lock request" in {
      parse(Seq(requestKey -> createLockRequest)) shouldBe Right(None)
    }

    "parse an unlock request" in {
      Seq((None, None, None), customControllers).foreach {
        case (unlockControllers, substitutionControllers, vestingControllers) =>
          parse(
            Seq(requestKey -> unlockRequest) ++ fullLockFields(
              glu.LockKind.FeaturedApp,
              provider,
              unlockControllers,
              substitutionControllers,
              vestingControllers,
            )
          ) shouldBe Right(
            Some(
              key(
                owner,
                spec(
                  featuredApp,
                  false,
                  unlockControllers,
                  substitutionControllers,
                  vestingControllers,
                ),
              )
            )
          )
      }
    }

    "parse a transfer request" in {
      Seq((None, None, None), customControllers).foreach {
        case (unlockControllers, substitutionControllers, vestingControllers) =>
          withClue("default lock status") {
            parse(
              Seq(requestKey -> transferRequest) ++ fullLockFields(
                glu.LockKind.SuperValidator,
                "sv1",
                unlockControllers,
                substitutionControllers,
                vestingControllers,
              )
            ) shouldBe Right(
              Some(
                key(
                  owner,
                  spec(
                    superValidator,
                    false,
                    unlockControllers,
                    substitutionControllers,
                    vestingControllers,
                  ),
                )
              )
            )
          }
          withClue("locked lock status with target lock owner") {
            parse(
              Seq(
                requestKey -> transferRequest,
                lockStatusKey -> glu.LockStatus.Locked.status,
                targetLockOwnerKey -> targetOwner,
              ) ++ fullLockFields(
                glu.LockKind.FeaturedApp,
                provider,
                unlockControllers,
                substitutionControllers,
                vestingControllers,
              )
            ) shouldBe Right(
              Some(
                key(
                  targetOwner,
                  spec(
                    featuredApp,
                    false,
                    unlockControllers,
                    substitutionControllers,
                    vestingControllers,
                  ),
                )
              )
            )
          }
          withClue("vesting lock status") {
            parse(
              Seq(requestKey -> transferRequest) ++
                vestingLockFields(glu.LockKind.ProvisionalFeaturedApp, provider, vestingControllers)
            ) shouldBe Right(
              Some(
                key(
                  owner,
                  spec(
                    provisionalFeaturedApp,
                    true,
                    unlockControllers,
                    substitutionControllers,
                    vestingControllers,
                  ),
                )
              )
            )
          }
      }
    }

    "parse a withdraw request" in {
      Seq(None, customControllers._3).foreach { vestingControllers =>
        parse(
          Seq(requestKey -> withdrawRequest, targetLockOwnerKey -> targetOwner) ++
            vestingLockFields(glu.LockKind.SuperValidator, "sv1", vestingControllers)
        ) shouldBe Right(
          Some(key(targetOwner, spec(superValidator, true, None, None, vestingControllers)))
        )
      }
    }

    "parse a substitute request" in {
      Seq((None, None, None), customControllers).foreach {
        case (unlockControllers, substitutionControllers, vestingControllers) =>
          withClue("full lock") {
            parse(
              Seq(requestKey -> substituteRequest, targetLockOwnerKey -> targetOwner) ++
                fullLockFields(
                  glu.LockKind.ProvisionalFeaturedApp,
                  provider,
                  unlockControllers,
                  substitutionControllers,
                  vestingControllers,
                )
            ) shouldBe Right(
              Some(
                key(
                  targetOwner,
                  spec(
                    provisionalFeaturedApp,
                    false,
                    unlockControllers,
                    substitutionControllers,
                    vestingControllers,
                  ),
                )
              )
            )
          }
          withClue("vesting lock") {
            parse(
              Seq(requestKey -> substituteRequest, targetLockOwnerKey -> targetOwner) ++
                vestingLockFields(glu.LockKind.FeaturedApp, provider, vestingControllers)
            ) shouldBe Right(
              Some(
                key(
                  targetOwner,
                  spec(
                    featuredApp,
                    true,
                    unlockControllers,
                    substitutionControllers,
                    vestingControllers,
                  ),
                )
              )
            )
          }
      }
    }

    "fail on invalid memos" in {
      val validFull =
        Seq(requestKey -> transferRequest) ++ fullLockFields(
          glu.LockKind.FeaturedApp,
          provider,
          None,
          None,
          None,
        )
      val validVesting =
        Seq(requestKey -> transferRequest) ++ vestingLockFields(
          glu.LockKind.FeaturedApp,
          provider,
          None,
        )

      Seq(
        (
          "field without value",
          memo(validFull) + "&foo",
          "Expected `key=value`, got: foo",
        ),
        (
          "field with multiple values",
          memo(validFull) + "&a=b=c",
          "Expected `key=value`, got: a=b=c",
        ),
        (
          "missing request",
          memo(without(validFull, requestKey)),
          s"Missing required memo key: '$requestKey'",
        ),
        (
          "unknown request",
          memo(updated(validFull, requestKey, "foo")),
          "Unknown request type: 'foo'",
        ),
        (
          "missing lock subject",
          memo(without(validFull, lockSubjectKey)),
          s"Missing required memo key: '$lockSubjectKey'",
        ),
        (
          "missing lock kind",
          memo(without(validFull, lockKindKey)),
          s"Missing required memo key: '$lockKindKey'",
        ),
        (
          "unknown lock kind",
          memo(updated(validFull, lockKindKey, "foo")),
          "Unknown lock kind: 'foo'",
        ),
        (
          "unknown lock status",
          memo(updated(validFull, lockStatusKey, "foo")),
          "Unknown lock status: 'foo'",
        ),
        (
          "missing vesting duration",
          memo(without(validVesting, vestingDurationKey)),
          s"Missing required memo key: '$vestingDurationKey'",
        ),
        (
          "non-numeric vesting duration",
          memo(updated(validVesting, vestingDurationKey, "foo")),
          s"Failed to parse memo key '$vestingDurationKey' as Long: 'foo'",
        ),
        (
          "missing target lock owner",
          memo(Seq(requestKey -> substituteRequest) ++ without(validFull, requestKey)),
          s"Missing required memo key: '$targetLockOwnerKey'",
        ),
        (
          "invalid controllers",
          memo(updated(validFull, unlockControllersKey, "unlock-controllers")),
          s"Error in memo key '$unlockControllersKey': ParsingFailure: expected json value got 'unlock...' (line 1, column 1)",
        ),
      ).foreach { case (description, memoString, expectedError) =>
        withClue(description) {
          parseTarget(dsoParty, senderParty, memoString) shouldBe Left(expectedError)
        }
      }

      withClue("invalid controllers") {
        parse(updated(validFull, unlockControllersKey, "foo")) match {
          case Left(error) => error should startWith(s"Error in memo key '$unlockControllersKey': ")
          case Right(result) => fail(s"Expected failure, got: $result")
        }
      }
    }
  }
}
