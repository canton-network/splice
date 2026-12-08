-- Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
-- SPDX-License-Identifier: Apache-2.0

-- Party to hosting participants mapping of the global synchronizer, used by the validator's topology metrics.
-- The last ingested offset of the store is tracked in store_last_ingested_offsets.
create table party_to_participant_store
(
    store_id     int    not null,
    party        text   not null,
    -- the hosting participants of the party.
    -- Empty if the party is still in the topology state but not hosted anywhere.
    participants text[] not null,
    primary key (store_id, party),
    foreign key (store_id) references store_descriptors (id)
);

-- Aggregates over party_to_participant_store, maintained on ingestion so that reading them
-- does not require scanning the whole store.
create table party_to_participant_party_counts
(
    store_id    int    not null,
    -- the number of parties in party_to_participant_store, including parties without hosting participants.
    num_parties bigint not null,
    primary key (store_id),
    foreign key (store_id) references store_descriptors (id)
);

create table party_to_participant_participant_counts
(
    store_id    int    not null,
    participant text   not null,
    -- the number of parties hosted by the participant; rows are deleted when this drops to zero.
    num_parties bigint not null,
    primary key (store_id, participant),
    foreign key (store_id) references store_descriptors (id)
);
