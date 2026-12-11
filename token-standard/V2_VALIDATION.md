## Token Standard V2 Daml API Validation

The V2 Daml APIs are ready for initial validation. A small number of minor cleanups remain, but these are **not expected to block validation efforts**.

Please provide feedback on this [PR that shows the V2 API changes relative to V1](https://github.com/hyperledger-labs/splice/pull/4562/changes), or via Slack/IM/Email.


### Scope

This validation phase aims to confirm that the V2 APIs can be correctly implemented and used in both token registries and trading applications, including mixed V1/V2 settlement scenarios.
It aims to do so by writing Daml script tests that mirror real-world use cases and workflows, using the provided test packages as a reference.

### Required Actions

**Token registry developers**

* Implement the V2 APIs in your token registry.
* Validate correctness by running TokenDvP-style tests against your implementation (e.g., analogous to `Splice.Tests.TestAmuletTokenDvP_V1V2Mixed`)

**Trading application developers**

* Adapt core workflows to use the V2 APIs.
* Verify that mixed-version (V1/V2) settlement works as expected.
* Use `Splice.Tests.TestAmuletTokenDvP_V1V2Mixed` and `Splice.Testing.Apps.TradingAppV2` as a reference and adapt them to your application.

### Setup

**Important:** base all your actions on the
   [`token-standard-v2-daml-preview` branch](https://github.com/hyperledger-labs/splice/tree/token-standard-v2-daml-preview)

1. Copy the non-test DARs from `/daml/dars/` in the into your validation project.
2. Copy the Daml script test packages from the same branch **as source code** to avoid cross-SDK issues.
3. Use the following as blueprints and adapt them to your asset and workflows:

   * `Splice.Tests.TestAmuletTokenDvP_V1V2Mixed`
   * `Splice.Testing.Apps.TradingAppV2`

### Expected Changes

* The API surface is considered stable enough for validation, but small refinements may still occur.
* Test coverage and example implementations will continue to improve.

---

## Appendix: Cleanup applied

### API Changes (no more changes expected)

* Replace `ChoiceExecutionMetadata` with concrete result types for `AllocationRequest_Reject`
  and `AllocationRequest_Withdraw` choices to prepare for an eventual future where interface definitions
  may be upgraded
- Use `authorizerHoldingCids` instead of `senderHoldingCids` in all V2 choice results that
  return holdings of the allocation authorizer
- Add an explicit `AllocationRequest_Accept` choice to provide a standard way for wallets to signal acceptance
  and provide replay protection for the creation of the corresponding allocations
- Add a new `Splice.Util.TokenWallet.BatchingUtilityV2` template with choices that implement the standard
  logic for accepting V1 and V2 requests in a V2 wallet.
- Reordered the `HoldingV2.Account` fields to put `owner` first for improved readability of debug output
- Return "holding change" as `TextMap [ContractId Holding]` where the keys are `instrumentId.id`s, so that
  callers can identify the holdings for a specific instrument without needing to fetch the holding.
- Replace buggy `netAllocationCreditAmount` with `netAllocationCreditAmounts` that properly distinguishes
  between legs of different instruments, and a map of credit amounts by instrument id.
- Export 'require' and 'isGreaterOrEqualR' and its variants from `Splice.TokenStandard.Utils` to simplify
  writing validation code in choice bodies.
- Extend token standard test infrastructure:
  - Add `TestTokenV1` to simulate settlement involving V1-only tokens
  - Add `TestTokenV2` to simulate settlement involving tokens with support for
    accountable holdings and multiple instruments maintained by the same `admin`
  - Add `MultiRegistry` to simulate the off-ledger APIs of multiple registries in a single test environment
  - Extend `TradingAppV2` to support mixed version settlement of trades involving V1-only tokens, and V1/V2 tokens
    whose allocations are created through either a V1 wallet or a V2 wallet
- Remove redundant `Splice.Testing.UtilsV2` module: use `Splice.Testing.Utils` instead
- Improve commentary on `V2.AllocationRequest` choices
- Add missing choice observers to `V2.TransferFactory_Transfer`
- Renamed `_extraObserverDefaultImpl` to `_extraObserversDefaultImpl` to reflect that it can return multiple observers
- Clarify that input holdings for `V2.TransferFactory_Transfer` must be of the transferred instrument
- Extend test infrastructure:
  - Add transfer support for `TestTokenV2`
  - `WalletClientV2` support for listing and accepting V1 and V2 transfer offers using the same functions
- Extend `BatchingUtilityV2` with support for accepting V2 transfer instructions
- Add utility functions to create metadata for [V1 transaction history parsing](https://docs.digitalasset.com/integrate/devnet/exchange-integration/txingestion.html#differences-between-1-step-deposits-and-withdrawals)
  to `Splice.TokenStandard.Utils`
- Bump the Daml SDK for building the V2 API packages to 3.4.11
- Change default implementation of `SettlementFactory_SettleBatch` to check uniqueness of transfer leg ids
  to provide better safety guarantees for code that identifies legs by their ids
- add default implementations for extra observers for `SettlementFactory_SettleBatch`  for public and private assets
- use `Account.id : Text` instead of `Optional Text` to ensure that wallets do not have to deal with
  two different kinds of defalt accounts (empty string vs None). Use "" as the default account identifier.
- Change version numbers of `splice-api-token-*-v2` packages to `1.0.0` to be consistent with the existing
  `splice-api-featured-app-v2` package, which also has version `1.0.0`
- *Drop the need for `extraSettlementAuthorizers` and `extraReceiptAuthorizers`* to use
  allocations created using `V1.AllocationFactory_Allocate` in a V2 settlement.
  - **motivation**: the extra actors on `SettlementFactory_SettleBatch` made it impossible to use V1 allocation with privacy,
    which was discovered by app providers attempting to implement the compatibility mode.
  - **key changes**:
    - The `V2.Allocation_Settle` choice always only requires authorization from the `executors` and
      the instrument `admin`. Apps can thus call `V2.SettlementFactory_SettleBatch` using `executors`
      authority only.
    - Apps need to create missing receipt allocations using their own delegation contracts from their
      traders. See the `TradingAppV2` implementation for an example of how to do this. Also note the
      use of `Splice.TokenStandard.Utils.ensureIsReceiptAllocation` to check
      that the allocation factory call delegation is for a receipt allocation only.
    - Asset owners must be aware that allocations created using `V1.AllocationFactory_Allocate` can
      be settled with only `executor` authority. They must only create allocations for `executors`
      that they trust to atomically settle trades involving their allocations.
- Introduce and implement event based reporting of all holdings changes and transfers:
  - motivation:
    - decouple the logic of executing a transfer from reporting it to external systems
    - simplify parsing for wallets: just look for `EventLog_HoldingsChange` events to understand all changes
      to the holdings of an account
  - add new API package `splice-api-token-transfer-events-v2`
  - add `Splice.Api.Token.TransferEventsV2` module
  - add `Splice.TokenStandard.Utils` convenience functions to log events for burns, mints, and transfers
  - emit `EventLog_HoldingsChange` events for all amulet choices, including properly tagging burns from ANS payments
    - includes adding metadata arguments for `AmuletRules.TransferOutput` and `TransferPreapproval_SendV2` choices
    - includes adding a `reason` argument for `AmuletRules_Mint`
    - includes populating the above arguments for both the locking and payments steps of
      the legacy ANS payment and subscription workflows in `splice-wallet-payments`
      and the legacy `TransferOffer` workflow in `splice-wallet`
  - emit `EventLog_HoldingsChange` events for `TestTokenV2` choices
- Introduce `AllocationRequest.originalRequestId` and `Allocation.originalAllocationId` fields, which
  can be used to track the same request or allocation across state updates,
  analogously to the `originalInstructionCid` of transfer and allocation instructions.
- Improve commentary on `AllocationRequest_Accept` to call out that there is no guarantee that
  wallets call the choice, and thus apps must clean up allocation requests independently
- Add `Monoid` instance for `Splice.Testing.Utils.OpenApiChoiceContext` to simplify writing tests
- Extend the token metadata API so instrument metadata can expose a `paused` flag and optional `pauseInfo`,
  allowing wallets and other clients to detect when an instrument is paused and why.
  This was done as a backwards-compatible change to `token-metadata-v1.yaml` to
  allow both V1 and V2 clients to benefit from this information without needing
  to upgrade to a new version of the metadata API.
- Add support for managing jointly controlled accounts via a token standard wallet
  - the general approach is that the other party must use the same action
    to confirm their agreement to an action. The state of pending actions is tracked
    in the `TransferInstruction`, `AllocationInstruction`, or `Allocation` contracts.
  - generalize `TransferInstruction_Accept` to accept the transfer as someone that needs
    to authorize it; e.g., the account provider of the sender might can use this
    choice to confirm that they agree to the transfer being offered to the recipient
  - add `AllocationInstruction_Accept` choice to confirm the creation of an allocation
  - validate the API on `TestTokenV2` by adding support for a rich variety of
    authorization configurations
- Use a uniform `AllocationResult` for `Allocation` choices to simplify working with them
- Add iterated settlement support across the V2 API packages so the allocation authorizer
  can authorize net funding up front, allow the executors to finalize the
  concrete transfer-leg sides at settlement time, and optionally carry reserved funding forward into later settlement
  iterations.
  - this enables use cases such as prefunding RFQ trades, and funding liquidity pools across multiple settlement iterations.
  - `splice-api-token-allocation-request-v2`:
    - add `RequestedAllocation` with `admin`, `transferLegSides`, `nextIterationFunding`, `committed`, and `meta`
    - change `AllocationRequestView.transferLegs` to `AllocationRequestView.allocations : [RequestedAllocation]`
    - move `requestedAt` and `settleAt` onto `AllocationRequestView`
  - `splice-api-token-allocation-v2`:
    - remove `requestedAt` and `settleAt` from `SettlementInfo`
    - change `TransferLeg.instrumentId` from `HoldingV2.InstrumentId` to plain `Text`, and add `TransferSide` / `TransferLegSide`
    - extend `AllocationSpecification` with `admin`, `transferLegSides`, `nextIterationFunding`, `committed`, and `meta`
    - extend `AllocationView` with `createdAt`, and `numIterations`
    - add `FinalizedAllocation`
    - extend `Allocation_Settle` with `extraTransferLegSides`, and `nextIterationFunding`
    - extend `Allocation_SettleResult` with `nextIterationAllocationCid`
  - `splice-api-token-transfer-events-v2` and token-standard utilities:
    - switch transfer and holdings-change reporting to `transferLegSides`
    - remove `TokenStandardUtils.allocationAdmin`, which is now trivial from `allocation.admin`
- Introduce committed allocations that lock the funds until settlement time.
  - `RequestedAllocation.committed` lets an app request creation of a committed allocation.
  - `AllocationSpecification.committed` records that commitment on the created allocation.
  - if `committed = True`, the authorizer cannot withdraw the allocation before the
    settlement deadline; if there is no settlement deadline, the authorizer cannot withdraw it at all.
    The allocation must instead be concluded by settlement, cancellation, or registry-specific expiry.
- Remove the `defaultAllocation_*Controllers` helper functions, as the default controller
  sets have become straightforward enough to inline in implementations.
- Introduce the notion of "special accounts" with `Account.owner = None`, which are under the control
  of the instrument admin. These are intended to be used by registries to report
  burns and mints as transfers. Registries can also use them for other purposes like for example
  allowing allocations to refer to an "anonymous settlement counterparty
  account" to enable trade settlement without disclosing the identity of the
  settlement counterparties.
  - adjust `TokenStandardUtils.netAllocationCreditAmounts` to not compute credits for the burn account as a receiver
    and neither compute debits for the mint account as the sender
  - test delivery-vs-burn and delivery-vs-mint scenarios using `TestTokenV2`
- Add an `expiresAt` field to transfer instruction and allocation instruction, so that registries
  can report and enforce a TTL for instructions that is shorter than the `executeBefore` or the `settlementDeadline` of the underlying transfer or allocation. Registries are expected to
  bump that TTL on updates to the instruction, so that only long times of inactivity lead to
  expiry.
- Improve the representation of the `availableActions` maps of `Allocation`, `AllocationInstruction`, `AllocationRequest`, and `TransferInstruction`
  - invert its type from `[Party] -> [Action]` to `Action -> [[Party]]` as that makes it easier to determine who can execute an action
  - remove the `description` and `meta` fields from the `_Custom` actions, as they bloat the representation and can be delivered
    out of band (or in the view's overall metadata) by the registry if needed.
- Polished documentation of Daml and HTTP APIs for the V2 token standard
  - introduced the `409` reponse code to report in-flight reassignments in the
  OpenAPI specs of the off-ledger APIs
- Rename `splice-token-standard-test-v1` to `splice-token-standard-v1-test`,
  and `splice-token-standard-test-v2` to `splice-token-standard-v2-test` so that the
  Splice build infrastructure correctly identifies them as test packages.
- Call out explicit limits on the number of legs, accounts, instruments, and parties that
  must be supported by registries when creating and settling allocations. The limits are chosen
  to be generous, while avoiding that the off-ledger APIs have to serve more than a few 100kB
  of reference data.
- Split the `TestTokenV2` implementation into separate util, holding, transfer, and allocation modules
  to improve maintainability and readability of the code.
- Support different `settlementDeadline`s on different allocations settled in the same batch
  - motivation: iterated allocations and top-up allocations are unlikely to have the same settlement deadline
  - implementation: move `settlementDeadline` out of `SettlementInfo` to `AllocationSpecification`, and
    inline `Reference` into `SettlementInfo` to make it more clear that the `SettlementInfo` is the
    way to link allocations to a settlement.
- Remove the `RequestedAllocation` type in favor of directly using `AllocationSpecification`
  to specify the requested allocations in an allocation requestd.
  - enables: creating a single allocation request for different `authorizer`s whose account parties
    are the same
  - required moving `AllocationSpecification.settlement` up to the `AllocationView` level
- Clarify that `V2.Allocation_Cancel` can be called by the `admin` to cancel expired allocations
- Call out the requirement that `V2.TransferFactory_Transfer` SHOULD complete in a single step
  if its actors include all parties required to authorize the transfer
- Remove `V2.AllocationRequest.settleAt` field, as it is redundant with the
  `settlementDeadline` of the requested allocations
- Bumped the Daml SDK for building the V2 API packages to 3.5.1, which changed their package hashes.
- Bumped the Daml SDK for building the V2 API packages to 3.5.2, which changed their package hashes.


### Utility and test library changes

- Implement the full V1 API for `TestTokenV2` in a reusable way; add the shared parts as compatibility tooling
  to `splice-token-standard-utils` to allow other token registries to reuse it
- Fix bug in `BatchingUtilityV2`, which was selecting the right holding contract-ids for non-basic accounts
  when batching V1 choices.
- Add `allocationSettlementTxHistoryV1ToMeta` utility function to `splice-token-standard-utils` to
  aid in creating metadata for V1 transaction history parsing for `V2.Allocation_Settle` choices.
- Add `transferAcceptanceTxHistoryV1ToMeta` utility function to `splice-token-standard-utils` to
  aid in creating metadata for V1 transaction history parsing for `V2.TransferInstruction_Accept` choices.
- Replace `allocationV2_cancelDefaultImplUsingV1` with `allocationV2_cancelDefaultImpl`, which requires only
  `exeuctors` authority and allows the `admin` to cancel expired allocations
- Remove `BackwardsCompatible V1.AllocationView` instance in favor of the more precise `upcast_v1_v2_AllocationView`
- Remove the default observer implementations for `TransferInstruction`,`AllocationInstruction`, `Allocation`, and `AllocationRequest`
  in favor of the uniform default to use `observer this` to mirror the default implementation of consuming choices.
  (Note: the default implementations on the factories are kept, as they do allow saving extra views for public assets.)
- Fix bugs in the default implementations of allocation extra observers and available actions
- Replace ``transferFactory_v2_senderActor_transferImpl`` with a more general ``transferFactory_v2_transferDefaultImplUsingV1``
  that can also be used for multi-actor choices (e.g., sender and receiver jointly authorizing a transfer)
- Removed superfluous `admin` argument from `burnAccount`, `mintAccount`, and `netAllocationCreditAmounts`. That
  argument is no longer required since we introduced special "owner-less" accounts for mint and burn
- Removed the `transferInstructionV2_availableActionsDefault` function, as inlining it into the implementations
  is trivial and invites the required thinking for registry implementors whether really only owners can act or not.
- Add `downcast_v2_v1_AllocationRequestView` for cases where the default computation of the `settlementDeadline` field
  used by `downcast V2.AllocationRequestView` is not suitable
- Fix the missing removal of metadata when upcasting from V1 to V2 datatypes.
- Adjust the pending action computations for `V1.TransferInstruction` and `V1.AllocationInstruction` to report
  all available actions of the V2 types.
- Use consistent naming for all metadata keys: `providerMetaKey`, `accountIdMetaKey`, `expiresAtMetaKey`, and `extraExecutorsMetaKey`
- Fix a namespacing mistake in the computation of the `expiresAtMetaKey`
- Remove redundant `textMapZipWithDefault`. Use `textMapMergeWithDefault` instead
- Removed the trivial `allocationRequestV2_withdrawImplV2Only` and `allocationRequestV2_rejectImplV2Only` functions,
  as inlining their logic makes the code more readable
- Fix `ensureIsReceiptAllocation` so that it does not allow creating an iterated allocation (and add tests for that)
- Reintroduce the `downcast V2.AllocationRequestView` function that automatically determines the settlement deadline
  based on the maximum of the ones of the allocations in the request, which is usually what one wants. This makes
  it more convenient to implement dual version allocation request templates.
- Change `OTCTrade_RequestAllocations` to not create requests for the trading venue itself, as the venue's allocations
  are created as part of the settlement transaction itself.
- Change `TestTokenV2` to allow using expired locked holdings as inputs; and fix a bug that allowed locked tokens to
  be used as inputs for allocations and transfers.
- Fix bug in `TestTokenV2` that allowed setting `requestedAt` in the future for both transfer and allocation instruction
- Fix bug in `allocationFactoryV1_allocateDefaultImplUsingV2` that copied the `settlement.requestedAt` instead of the
  `arg.requestedAt` into the V2 allocation factory argument
- Allow creating Amulet allocations with the burn account as their target.
- Add the ability to filter the `ChoiceContext` of the `Allocation_Settle` calls to the
  `settlementFactoryV2_settleBatchDefaultImpl`; and use it in `TestTokenV2` to filter the
  account maps to only the one of the allocation authorizer to avoid leaking
  information about unrelated counter-parties.
- Check the `committed` flag of allocations in `allocationV2_withdrawDefaultImplUsingV1` as a prudent engineering measure
- Add the optional `synchronizerId` field to the requests of the off-ledger APIs that return factories or choice contexts,
  so that clients can request the factory and disclosed contracts required to submit against their target synchronizer.
  This was done as a backwards-compatible change to both the V1 and V2 OpenAPI specs, so that both V1 and V2 clients
  can build multi-synchronizer apps.
