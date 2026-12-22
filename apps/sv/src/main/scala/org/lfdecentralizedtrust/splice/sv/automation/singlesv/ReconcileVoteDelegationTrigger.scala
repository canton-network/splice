// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.sv.automation.singlesv

import com.daml.ledger.javaapi.data.codegen.HasCommands
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.logging.pretty.{Pretty, PrettyPrinting}
import com.digitalasset.canton.topology.{PartyId, SynchronizerId}
import com.digitalasset.canton.topology.admin.grpc.TopologyStoreId
import com.digitalasset.canton.tracing.TraceContext
import com.digitalasset.canton.util.MonadUtil
import io.opentelemetry.api.trace.Tracer
import org.apache.pekko.stream.Materializer
import org.lfdecentralizedtrust.splice.automation.{
  PollingParallelTaskExecutionTrigger,
  TaskFailed,
  TaskNoop,
  TaskOutcome,
  TaskSuccess,
  TriggerContext,
}
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.DsoRules
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.votedelegation.VoteDelegation
import org.lfdecentralizedtrust.splice.environment.{
  DarResources,
  PackageVersionSupport,
  ParticipantAdminConnection,
  SpliceLedgerConnection,
}
import org.lfdecentralizedtrust.splice.environment.TopologyAdminConnection.TopologyTransactionType.AuthorizedState
import org.lfdecentralizedtrust.splice.store.MultiDomainAcsStore.QueryResult
import org.lfdecentralizedtrust.splice.sv.store.{SvDsoStore, SvSvStore}
import org.lfdecentralizedtrust.splice.util.Contract

import scala.concurrent.{ExecutionContext, Future}

/** Keeps the delegation of this SV's governance votes as configured: one VoteDelegation to the
  * configured voter party, and none to any other party, so none at all if no voter party is set.
  *
  * A delegation to a new voter party replaces the old ones in one transaction. Archiving never waits
  * for the new delegation: if it cannot be created yet, the old ones are archived on their own.
  *
  * Once the SV is offboarded, it keeps no delegation, whatever the configured voter party. Only the
  * SV party can archive its delegations, and only for a short time: the other SVs then remove the
  * SV's sequencer from the synchronizer, the only one that its participant submits to, and the SV
  * app of an offboarded SV does not complete its initialization after a restart. A delegation left
  * behind is of no use to its voter party, as the DsoRules reject the votes of a party that is not
  * an SV.
  */
class ReconcileVoteDelegationTrigger(
    override protected val context: TriggerContext,
    svStore: SvSvStore,
    dsoStore: SvDsoStore,
    connection: SpliceLedgerConnection,
    participantAdminConnection: ParticipantAdminConnection,
    packageVersionSupport: PackageVersionSupport,
    synchronizerId: SynchronizerId,
    configuredVoterParty: Option[PartyId],
)(implicit
    ec: ExecutionContext,
    mat: Materializer,
    tracer: Tracer,
) extends PollingParallelTaskExecutionTrigger[ReconcileVoteDelegationTrigger.Task] {

  import ReconcileVoteDelegationTrigger.*

  private val svParty = svStore.key.svParty
  private val dsoParty = svStore.key.dsoParty

  // A rejected voter party is reported on every run instead of failing the SV app at startup, and
  // treated as unset: the SV keeps no delegation until the configuration is fixed.
  private val validatedVoterParty = validateVoterParty(configuredVoterParty, svParty, dsoParty)
  private val voterParty: Option[PartyId] = validatedVoterParty.toOption.flatten
  private val configError: Option[String] = validatedVoterParty.left.toOption

  override protected def retrieveTasks()(implicit tc: TraceContext): Future[Seq[Task]] =
    currentState().map { case (delegations, svOffboarded) =>
      val task = Task(planFor(delegations.value, svOffboarded), configError, svOffboarded)
      if (task.plan.isEmpty && task.configError.isEmpty) Seq.empty else Seq(task)
    }

  override protected def completeTask(task: Task)(implicit tc: TraceContext): Future[TaskOutcome] =
    for {
      // Plan again from the current state: the store may have caught up with an earlier attempt.
      (delegations, svOffboarded) <- currentState()
      current = planFor(delegations.value, svOffboarded)
      progress <- reconcile(current, delegations.offset)
    } yield {
      val all = progress ++ Progress(
        infos = Option
          .when(svOffboarded)(
            s"SV party ${svParty.toProtoPrimitive} has been offboarded, so it keeps no delegation of its votes"
          )
          .toList,
        warnings = configError.map(e => s"ignoring $e").toList,
      )
      if (all.warnings.nonEmpty)
        TaskFailed((all.warnings ++ all.done ++ all.infos).mkString("; "))
      else if (all.done.nonEmpty) TaskSuccess((all.done ++ all.infos).mkString("; "))
      else if (all.infos.nonEmpty) {
        all.infos.foreach(logger.info(_))
        TaskNoop
      } else TaskSuccess("the delegation of votes is already as configured")
    }

  override protected def isStaleTask(task: Task)(implicit tc: TraceContext): Future[Boolean] =
    // completeTask plans from the current state
    Future.successful(false)

  /** The SV's delegations, and whether the SV is offboarded in the DsoRules in the DSO store. */
  private def currentState()(implicit
      tc: TraceContext
  ): Future[(QueryResult[Seq[Delegation]], Boolean)] =
    for {
      delegations <- svStore.listVoteDelegationsWithOffset()
      dsoRules <- dsoStore.lookupDsoRulesWithState()
    } yield (delegations, dsoRules.exists(rules => isOffboarded(svParty, rules.payload)))

  // TODO(#8275): also archive the delegations of an SV whose SV app was down when the SV was
  // offboarded. After a restart that SV app does not complete its initialization, so this
  // trigger never runs there.
  private def planFor(delegations: Seq[Delegation], svOffboarded: Boolean): Plan =
    plan(if (svOffboarded) None else voterParty, svParty, dsoParty, delegations)

  private def reconcile(plan: Plan, offset: Long)(implicit tc: TraceContext): Future[Progress] = {
    val now = context.clock.now
    for {
      // Archiving a delegation involves its voter party, whose participants must still be able to
      // use the package.
      archivableVoters <- MonadUtil
        .sequentialTraverse(plan.toArchive.map(voterOf).distinct) { voter =>
          packageVersionSupport
            .supportsVoteDelegation(Seq(svParty, voter), now)
            .map(support => Option.when(support.supported)(voter))
        }
        .map(_.flatten)
      archivable = plan.toArchive.filter(c => archivableVoters.contains(voterOf(c)))
      stuck = plan.toArchive.filterNot(c => archivableVoters.contains(voterOf(c)))
      creationSupport <- plan.toCreate match {
        case Some(voter) =>
          packageVersionSupport
            .supportsVoteDelegation(
              (Seq(dsoParty, svParty, voter) ++ archivableVoters).distinct,
              now,
            )
            .map(Some(_))
        case None => Future.successful(None)
      }
      progress <- (plan.toCreate, creationSupport) match {
        case (Some(voter), Some(support)) if support.supported =>
          submit(archivable, Some(voter), support.packageIds, offset)
        case _ =>
          for {
            archived <-
              if (archivable.isEmpty) Future.successful(Progress())
              else submit(archivable, None, Seq.empty, offset)
            notCreated <- plan.toCreate match {
              case Some(voter) => explainWhyNotCreated(voter, archivableVoters, now)
              case None => Future.successful(Progress())
            }
          } yield archived ++ notCreated
      }
    } yield progress ++ Progress(warnings =
      stuck.map(c => s"cannot archive ${describe(c)} yet: $notArchivableReason")
    )
  }

  private def submit(
      toArchive: Seq[Delegation],
      toCreate: Option[PartyId],
      preferredPackageIds: Seq[String],
      offset: Long,
  )(implicit tc: TraceContext): Future[Progress] = {
    val commands: Seq[HasCommands] =
      toArchive.map(c => c.contractId.exerciseArchive(): HasCommands) ++
        toCreate.toList.map(voter =>
          new VoteDelegation(
            dsoParty.toProtoPrimitive,
            svParty.toProtoPrimitive,
            voter.toProtoPrimitive,
          ).create(): HasCommands
        )
    val submission = connection.submit(actAs = Seq(svParty), readAs = Seq.empty, update = commands)
    val submitted = toCreate match {
      case Some(voter) =>
        submission
          .withDedup(
            SpliceLedgerConnection.CommandId(
              "org.lfdecentralizedtrust.splice.sv.createVoteDelegation",
              Seq(svParty, voter),
            ),
            offset,
          )
          .withSynchronizerId(synchronizerId)
          .withPreferredPackage(preferredPackageIds)
          .yieldUnit()
      case None =>
        submission.noDedup.withSynchronizerId(synchronizerId).yieldUnit()
    }
    submitted.map(_ =>
      Progress(done =
        toCreate.toList.map(voter =>
          s"created a delegation to voter party ${voter.toProtoPrimitive}"
        ) ++
          toArchive.map(c => s"archived ${describe(c)}")
      )
    )
  }

  private def explainWhyNotCreated(
      voter: PartyId,
      archivedVoters: Seq[PartyId],
      now: CantonTimestamp,
  )(implicit tc: TraceContext): Future[Progress] = {
    // The voter parties of the delegations archived just now may be all that kept the new one from
    // being created in the same transaction.
    val supportedWithoutArchivedVoters =
      if (archivedVoters.isEmpty) Future.successful(false)
      else
        packageVersionSupport
          .supportsVoteDelegation(Seq(dsoParty, svParty, voter), now)
          .map(_.supported)
    supportedWithoutArchivedVoters.flatMap {
      case true =>
        val archived = archivedVoters.map(_.toProtoPrimitive).mkString(", ")
        Future.successful(
          Progress(infos =
            Seq(
              s"creating the delegation to voter party ${voter.toProtoPrimitive} after archiving those to $archived"
            )
          )
        )
      case false =>
        packageVersionSupport.supportsVoteDelegation(Seq(dsoParty), now).flatMap {
          case support if !support.supported =>
            Future.successful(
              Progress(infos =
                Seq(
                  s"not creating a delegation to voter party ${voter.toProtoPrimitive} yet: the DSO has not adopted splice-dso-governance $minimumVersion or later yet"
                )
              )
            )
          case _ => voterPartyProblem(voter).map(problem => Progress(warnings = Seq(problem)))
        }
    }
  }

  /** Why the voter party cannot be a stakeholder of a delegation, for the operator. */
  private def voterPartyProblem(voter: PartyId)(implicit tc: TraceContext): Future[String] = {
    val cannotCreate = s"cannot create a delegation to voter party ${voter.toProtoPrimitive}"
    participantAdminConnection
      .listPartyToParticipant(
        store = Some(TopologyStoreId.Synchronizer(synchronizerId)),
        filterParty = voter.filterString,
      )
      .map(_.filter(_.mapping.partyId == voter).flatMap(_.mapping.participantIds).distinct)
      .flatMap {
        case Seq() =>
          Future.successful(
            s"$cannotCreate: the party is not hosted on any participant connected to synchronizer ${synchronizerId.toProtoPrimitive}. Check the configured voter party, and that it is allocated on a validator node connected to that synchronizer"
          )
        case participants =>
          MonadUtil
            .sequentialTraverse(participants) { participant =>
              participantAdminConnection
                .listVettedPackages(participant, synchronizerId, AuthorizedState)
                .map(vetted =>
                  Option.unless(
                    vetted
                      .flatMap(_.mapping.packages.map(_.packageId))
                      .exists(supportingPackageIds.contains)
                  )(participant)
                )
            }
            .map(_.flatten)
            .map {
              case Seq() =>
                val hosting = participants.map(_.toProtoPrimitive).mkString(", ")
                s"$cannotCreate: it cannot use splice-dso-governance $minimumVersion or later together with SV party ${svParty.toProtoPrimitive} yet, although its participants $hosting have vetted it"
              case notVetting =>
                s"$cannotCreate: its participants ${notVetting.map(_.toProtoPrimitive).mkString(", ")} have not vetted splice-dso-governance $minimumVersion or later. The operator of the validator node hosting the party must upload the splice-dso-governance DAR of that version or later, which validator nodes do not vet on their own"
            }
      }
  }
}

object ReconcileVoteDelegationTrigger {

  type Delegation = Contract[VoteDelegation.ContractId, VoteDelegation]

  private val minimumVersion = DarResources.dsoGovernance_0_1_33.metadata.version

  private val supportingPackageIds: Set[String] = DarResources.dsoGovernance.all
    .filter(_.metadata.version >= minimumVersion)
    .map(_.packageId)
    .toSet

  private val notArchivableReason =
    s"the participants hosting its voter party cannot use splice-dso-governance $minimumVersion or later, for example because the party is no longer hosted or the package is no longer vetted. Neither can the voter party use the delegation until they can, and it is archived as soon as they can"

  /** The voter party to keep a delegation for, or why the configured one is rejected.
    *
    * The SV party is rejected as an SV votes as itself, and the Daml model rejects such a delegation.
    * The DSO party is rejected as no single node can submit commands for it once the DSO has more than
    * one SV, so nobody could vote with the delegation.
    * Another SV's party is accepted, as is a party that other SVs delegate to as well.
    */
  def validateVoterParty(
      configured: Option[PartyId],
      svParty: PartyId,
      dsoParty: PartyId,
  ): Either[String, Option[PartyId]] =
    configured match {
      case Some(voter) if voter == svParty =>
        Left(
          s"the configured voter party ${voter.toProtoPrimitive}: it is the SV party itself, which votes without a delegation"
        )
      case Some(voter) if voter == dsoParty =>
        Left(
          s"the configured voter party ${voter.toProtoPrimitive}: it is the DSO party, which no single node can act for, so nobody could vote with the delegation"
        )
      case other => Right(other)
    }

  /** Whether the DsoRules list the SV party as offboarded, and not as an SV. Such a party never
    * becomes an SV again, as the DsoRules reject onboarding a party that has been offboarded, so its
    * delegations could never be used again: the DsoRules reject the vote requests and votes of a
    * party that is not an SV. An SV that is onboarded again has a new party.
    *
    * An SV can be listed as offboarded as well: DsoRules_ExpireSvOnboardingConfirmed lists the party
    * of the expired contract, also if the party has become an SV with another one.
    */
  def isOffboarded(svParty: PartyId, dsoRules: DsoRules): Boolean = {
    val party = svParty.toProtoPrimitive
    dsoRules.offboardedSvs.containsKey(party) && !dsoRules.svs.containsKey(party)
  }

  final case class Plan(toArchive: Seq[Delegation], toCreate: Option[PartyId]) {
    def isEmpty: Boolean = toArchive.isEmpty && toCreate.isEmpty
  }

  /** What to archive and create so that the SV keeps exactly one delegation to `voterParty`, or
    * none if it is unset. Of several delegations to the voter party, it keeps the oldest one.
    * Delegations of other SVs are left alone, also if they are to the same voter party.
    */
  def plan(
      voterParty: Option[PartyId],
      svParty: PartyId,
      dsoParty: PartyId,
      delegations: Seq[Delegation],
  ): Plan = {
    val own = delegations.filter(_.payload.sv == svParty.toProtoPrimitive)
    val kept = voterParty.flatMap { voter =>
      own
        .filter(c =>
          c.payload.voterParty == voter.toProtoPrimitive &&
            c.payload.dso == dsoParty.toProtoPrimitive
        )
        .minByOption(c => (c.createdAt, c.contractId.contractId))
    }
    Plan(
      toArchive = own.filterNot(c => kept.exists(_.contractId == c.contractId)),
      toCreate = voterParty.filter(_ => kept.isEmpty),
    )
  }

  final case class Task(plan: Plan, configError: Option[String], svOffboarded: Boolean)
      extends PrettyPrinting {
    override def pretty: Pretty[this.type] =
      prettyOfClass(
        param("toArchive", _.plan.toArchive.map(describe(_).unquoted)),
        paramIfDefined("toCreate", _.plan.toCreate),
        paramIfDefined("configError", _.configError.map(_.unquoted)),
        paramIfTrue("svOffboarded", _.svOffboarded),
      )
  }

  private final case class Progress(
      done: Seq[String] = Seq.empty,
      infos: Seq[String] = Seq.empty,
      warnings: Seq[String] = Seq.empty,
  ) {
    def ++(other: Progress): Progress =
      Progress(done ++ other.done, infos ++ other.infos, warnings ++ other.warnings)
  }

  private def voterOf(delegation: Delegation): PartyId =
    PartyId.tryFromProtoPrimitive(delegation.payload.voterParty)

  private def describe(delegation: Delegation): String =
    s"delegation ${delegation.contractId.contractId} to voter party ${delegation.payload.voterParty}"
}
