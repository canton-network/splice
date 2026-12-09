-- Copyright (c) 2026 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
-- SPDX-License-Identifier: Apache-2.0

-- Historical DsoRules contracts: one row per DsoRules contract that was ever created (see DbDsoRulesStore).
-- Never pruned.
create table dso_rules_store
(
    -- The id of the TxLog store of the app's ACS store, which this table is ingested together with.
    store_id        int    not null,

    -- Data identifying the transaction in which the contract was created.
    record_time     bigint not null,
    synchronizer_id text   not null,
    update_id       text   not null,

    -- Event number of the create within the transaction tree, assigned like votes_store_results.event_number,
    -- so that it is identical across SVs.
    event_number    int    not null,

    contract_id     text   not null,

    -- The package of the template of the created contract.
    package_id      text   not null,

    payload         jsonb  not null,

    -- The format of payload, see DbDsoRulesStore.PayloadFormat.
    payload_format  smallint not null,

    -- Why the payload is not in format 1 (DbDsoRulesStore.PayloadFormat.Transcode), if it could not be encoded.
    error           text,

    -- The contract id identifies the create, also across the sources of the rows: ingestion, and backfilling
    -- from the update history (which includes the creates of the initial DsoRules of a migration, all of which
    -- have the same record time) and from peers.
    constraint dso_rules_store_pkey primary key (store_id, contract_id),

    constraint dso_rules_store_store_id_fkey foreign key (store_id) references store_descriptors (id)
);

-- Ordering of the DsoRules by their position in the ledger.
create index dso_rules_store_sid_rt_en on dso_rules_store (store_id, record_time, event_number);
