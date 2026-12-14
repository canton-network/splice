// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.util

import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.time.Clock
import com.digitalasset.canton.topology.PartyId
import com.digitalasset.canton.tracing.TraceContext
import com.digitalasset.nonempty.NonEmpty
import org.lfdecentralizedtrust.splice.codegen.java.splice.amulet
import org.lfdecentralizedtrust.splice.codegen.java.splice.governancelock
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.DsoRules
import org.lfdecentralizedtrust.splice.codegen.java.splice.api.token.metadatav1
import org.lfdecentralizedtrust.splice.codegen.java.splice.api.token.metadatav1.AnyContract
import org.lfdecentralizedtrust.splice.codegen.java.splice.round
import org.lfdecentralizedtrust.splice.scan.store.ScanStore
import org.lfdecentralizedtrust.splice.store.{ChoiceContextContractFetcher, PageLimit}
import org.lfdecentralizedtrust.splice.util.{
  AmuletConfigSchedule,
  Contract,
  ContractWithState,
  SwitchOverTimes,
  TokenStandardMetadata,
}

import java.time.Instant
import scala.collection.mutable
import scala.collection.mutable.ListBuffer
import scala.concurrent.{ExecutionContext, Future}
import cats.implicits.toTraverseOps

abstract class ChoiceContextBuilder[DisclosedContract, ChoiceContext, Self](
    val activeSynchronizerId: String,
    val excludeDebugFields: Boolean,
) { self: Self =>

  protected def toTokenStandardDisclosedContract[TCid, T](
      contract: Contract[TCid, T],
      synchronizerId: String,
      excludeDebugFields: Boolean,
  ): DisclosedContract

  val disclosedContracts: ListBuffer[DisclosedContract] = ListBuffer.empty
  val contextEntries: mutable.Map[String, metadatav1.AnyValue] = mutable.Map.empty

  def disclose(contract: Contract[?, ?]): Self = {
    disclosedContracts.addOne(
      toTokenStandardDisclosedContract(contract, activeSynchronizerId, excludeDebugFields)
    )
    this
  }

  def discloseAll(contracts: Iterable[Contract[?, ?]]): Self = {
    disclosedContracts.addAll(
      contracts.map(toTokenStandardDisclosedContract(_, activeSynchronizerId, excludeDebugFields))
    )
    this
  }

  def addContract(contextKey: String, contract: Contract[?, ?]): Self = {
    contextEntries.addOne(
      contextKey ->
        new metadatav1.anyvalue.AV_ContractId(
          new AnyContract.ContractId(contract.contractId.contractId)
        )
    )
    disclose(contract)
  }

  def addContract(keyedContract: (String, Contract[?, ?])): Self =
    this.addContract(keyedContract._1, keyedContract._2)

  def addContracts(keyedContracts: (String, Contract[?, ?])*): Self = {
    keyedContracts.foreach(this.addContract)
    this
  }

  def addOptionalContract(
      contextKey: String,
      optContract: Option[Contract[?, ?]],
  ): Self = {
    optContract.foreach(addContract(contextKey, _))
    this
  }

  def addOptionalContract(
      keyedContract: (String, Option[Contract[?, ?]])
  ): Self = addOptionalContract(keyedContract._1, keyedContract._2)

  def addOptionalContracts(
      keyedContracts: (String, Option[ContractWithState[?, ?]])*
  ): Self = {
    keyedContracts.foreach(x => addOptionalContract(x._1, x._2.map(_.contract)))
    this
  }

  def addBool(contextKey: String, value: Boolean): Self = {
    contextEntries.addOne(contextKey -> new metadatav1.anyvalue.AV_Bool(value))
    this
  }

  def addFeaturedAppRight(
      clock: Clock,
      dsoRules: DsoRules,
      optFeaturedAppRight: Option[
        ContractWithState[amulet.FeaturedAppRight.ContractId, amulet.FeaturedAppRight]
      ],
  ): Self = {
    if (SwitchOverTimes.omitFeaturedAppRightInChoiceContext(clock, dsoRules)) {
      this
    } else {
      addOptionalContract(
        "featured-app-right" -> optFeaturedAppRight.map(_.contract)
      )
    }
  }

  def build(): ChoiceContext
}

object ChoiceContextBuilder {
  private def getAmuletRulesTransferContext[
      DisclosedContract,
      ChoiceContext,
      Builder <: ChoiceContextBuilder[DisclosedContract, ChoiceContext, Builder],
  ](
      store: ScanStore,
      clock: Clock,
      newBuilder: String => Builder,
  )(implicit
      ec: ExecutionContext,
      tc: TraceContext,
  ): Future[(Builder, round.OpenMiningRound)] = {
    val now = clock.now
    for {
      amuletRules <- store.getAmuletRules()
      newestOpenRound <- store
        .lookupLatestUsableOpenMiningRound(now)
        .map(
          _.getOrElse(
            throw io.grpc.Status.NOT_FOUND
              .withDescription(s"No open usable OpenMiningRound found.")
              .asRuntimeException()
          )
        )
      // TODO(#4950) Don't include amulet rules and newest open round when informees all have vetted the newest version.
      externalPartyConfigStateO <- store.lookupLatestExternalPartyConfigState()
    } yield {
      val choiceContextBuilder: Builder = newBuilder(
        AmuletConfigSchedule(amuletRules.payload.configSchedule)
          .getConfigAsOf(now)
          .decentralizedSynchronizer
          .activeSynchronizer
      )

      (
        choiceContextBuilder
          .addContracts(
            "amulet-rules" -> amuletRules,
            "open-round" -> newestOpenRound.contract,
          )
          .addOptionalContract("external-party-config-state" -> externalPartyConfigStateO),
        newestOpenRound.contract.payload,
      )
    }
  }

  def getTwoStepTransferContext[DisclosedContract, ChoiceContext, Builder <: ChoiceContextBuilder[
    DisclosedContract,
    ChoiceContext,
    Builder,
  ]](
      description: String,
      lockedAmuletIdOpt: Option[amulet.LockedAmulet.ContractId],
      expiryOpt: Option[Instant],
      requireLockedAmulet: Boolean,
      featuredProvider: Option[PartyId],
      store: ScanStore,
      fetcher: ChoiceContextContractFetcher,
      clock: Clock,
      newBuilder: String => Builder,
  )(implicit
      ec: ExecutionContext,
      tc: TraceContext,
  ): Future[ChoiceContext] = {
    for {
      optLockedAmulet <- lockedAmuletIdOpt.flatTraverse { lockedAmuletId =>
        fetcher.lookupContractById(
          amulet.LockedAmulet.COMPANION
        )(lockedAmuletId)
      }
      (choiceContextBuilder, _) <- getAmuletRulesTransferContext[
        DisclosedContract,
        ChoiceContext,
        Builder,
      ](store, clock, newBuilder)
      featuredAppRightO <- featuredProvider.fold(
        Future.successful[Option[
          ContractWithState[amulet.FeaturedAppRight.ContractId, amulet.FeaturedAppRight]
        ]](None)
      )(provider =>
        store.lookupFeaturedAppRight(
          provider
        )
      )
      dsoRules <- store.getDsoRules()
    } yield {
      if (optLockedAmulet.isEmpty) {
        // the locked amulet did expire and was unlocked
        if (requireLockedAmulet) {
          val expiresAt = expiryOpt.map(CantonTimestamp.fromInstant)
          throw io.grpc.Status.NOT_FOUND
            .withDescription(
              s"LockedAmulet '$lockedAmuletIdOpt' not found for $description, which expires on $expiresAt"
            )
            .asRuntimeException()
        } else {
          // only communicate that the amulet does not need to be unlocked
          newBuilder(choiceContextBuilder.activeSynchronizerId)
            .addBool(TokenStandardMetadata.expireLockKey, false)
            .build()
        }
      } else {
        optLockedAmulet.foreach(contract => choiceContextBuilder.disclose(contract))
        choiceContextBuilder
          // the choice implementation should only attempt to expire the lock if it exists
          .addBool(TokenStandardMetadata.expireLockKey, optLockedAmulet.isDefined)
          .addFeaturedAppRight(clock, dsoRules.payload, featuredAppRightO)
          .build()
      }
    }
  }

  def getGovernanceLockContext[DisclosedContract, ChoiceContext, Builder <: ChoiceContextBuilder[
    DisclosedContract,
    ChoiceContext,
    Builder,
  ]](
      description: String,
      lockedAmuletId: Option[amulet.LockedAmulet.ContractId],
      requireLockedAmulet: Boolean,
      store: ScanStore,
      fetcher: ChoiceContextContractFetcher,
      clock: Clock,
      newBuilder: String => Builder,
  )(implicit
      ec: ExecutionContext,
      tc: TraceContext,
  ): Future[ChoiceContext] = {
    for {
      optLockedAmulet <- lockedAmuletId.flatTraverse { id =>
        fetcher.lookupContractById(amulet.LockedAmulet.COMPANION)(id)
      }
      (choiceContextBuilder, _) <- getAmuletRulesTransferContext[
        DisclosedContract,
        ChoiceContext,
        Builder,
      ](store, clock, newBuilder)
    } yield optLockedAmulet match {
      case None if requireLockedAmulet =>
        throw io.grpc.Status.NOT_FOUND
          .withDescription(
            s"LockedAmulet '${lockedAmuletId.fold("")(_.contractId)}' not found for $description"
          )
          .asRuntimeException()
      case _ =>
        optLockedAmulet.foreach(contract => choiceContextBuilder.disclose(contract))
        choiceContextBuilder.build()
    }
  }

  /** Acceptance of a governance lock proposal merges at most this many locks by key. */
  private val maxGovernanceLocksByKey = 20

  def getGovernanceLockProposalData(
      description: String,
      key: governancelock.GovernanceLockKey,
      requireLock: Boolean,
      requireLockedAmulet: Boolean,
      proposalLockedAmulet: Option[amulet.LockedAmulet.ContractId],
      store: ScanStore,
      fetcher: ChoiceContextContractFetcher,
  )(implicit ec: ExecutionContext, tc: TraceContext): Future[
    (
        Seq[Contract[governancelock.GovernanceLock.ContractId, governancelock.GovernanceLock]],
        Seq[Contract[amulet.LockedAmulet.ContractId, amulet.LockedAmulet]],
    )
  ] = {
    def notFound(error: String): Nothing =
      throw io.grpc.Status.NOT_FOUND.withDescription(error).asRuntimeException()

    for {
      locks <- store.listGovernanceLocksByKey(key, PageLimit.tryCreate(maxGovernanceLocksByKey))
      _ = if (requireLock && locks.isEmpty)
        notFound(s"No GovernanceLock with key $key found for $description")
      lockedAmuletCids = locks.map(_.payload.lockedAmulet) ++ proposalLockedAmulet
      unorderedLockedAmulets <- NonEmpty.from(lockedAmuletCids) match {
        case Some(lockedAmuletCids) =>
          fetcher.lookupContractsById(amulet.LockedAmulet.COMPANION)(lockedAmuletCids)
        case None => Future.successful(Seq.empty)
      }
      // `lookupContractsById` returns the contracts in no particular order; restore the order of
      // the locks so that the disclosed contracts are the same across calls and scan instances
      lockedAmuletsById = unorderedLockedAmulets.map(c => c.contractId.contractId -> c).toMap
      lockedAmulets = lockedAmuletCids.map(_.contractId).distinct.flatMap(lockedAmuletsById.get)
      found = lockedAmuletsById.keySet
      _ = if (requireLockedAmulet)
        locks
          .find(lock => !found(lock.payload.lockedAmulet.contractId))
          .foreach { lock =>
            val lockedAmuletId = lock.payload.lockedAmulet
            notFound(
              s"LockedAmulet '${lockedAmuletId.contractId}' of GovernanceLock " +
                s"'${lock.contractId.contractId}' not found for $description"
            )
          }
      _ = proposalLockedAmulet.foreach { cid =>
        if (!found(cid.contractId))
          notFound(s"LockedAmulet '${cid.contractId}' not found for $description")
      }
    } yield (locks.map(_.contract), lockedAmulets)
  }

  /** Discloses the `LockedAmulet`s of the governance locks that the accept of a governance lock
    * proposal resolves by key, as the controller may not be able to see them.
    *
    * Also discloses the locks themselves when `discloseLocks` is `true`.
    */
  def getGovernanceLockProposalContext[
      DisclosedContract,
      ChoiceContext,
      Builder <: ChoiceContextBuilder[DisclosedContract, ChoiceContext, Builder],
  ](
      description: String,
      key: governancelock.GovernanceLockKey,
      discloseLocks: Boolean,
      requireLockedAmulet: Boolean,
      proposalLockedAmulet: Option[amulet.LockedAmulet.ContractId],
      store: ScanStore,
      fetcher: ChoiceContextContractFetcher,
      clock: Clock,
      newBuilder: String => Builder,
  )(implicit ec: ExecutionContext, tc: TraceContext): Future[ChoiceContext] =
    for {
      data <- getGovernanceLockProposalData(
        description,
        key,
        requireLock = true,
        requireLockedAmulet,
        proposalLockedAmulet,
        store,
        fetcher,
      )
      (locks, lockedAmulets) = data
      (choiceContextBuilder, _) <- getAmuletRulesTransferContext[
        DisclosedContract,
        ChoiceContext,
        Builder,
      ](store, clock, newBuilder)
      _ = if (discloseLocks) choiceContextBuilder.discloseAll(locks)
      result = choiceContextBuilder.discloseAll(lockedAmulets).build()
    } yield result
}
