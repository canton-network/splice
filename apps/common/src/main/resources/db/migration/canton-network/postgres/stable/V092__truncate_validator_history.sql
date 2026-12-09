-- Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
-- SPDX-License-Identifier: Apache-2.0

-- The validator app stopped ingesting and using update history in #4880 and #5523. Before that, the validator process
-- created one history for DbValidatorStore, one per onboarded user for DbUserWalletStore, and one per external party
-- for DbExternalPartyWalletStore. The rows of these histories are never read anymore, so we truncate them to let
-- operators reclaim the disk space.
--
-- The update history tables are only truncated if all descriptors belong to the validator app (a store_name that is
-- NULL counts as not belonging to it). All apps share the same DB schema, so a Scan app that shares its DB with a
-- validator must keep its history, and the SV and Splitwell apps are handled by V051. This is why we truncate instead of drop.
--
-- A single TRUNCATE without CASCADE is used on purpose: if a table that references the history is ever missing from
-- the list, the migration fails loudly instead of silently truncating more than intended.
-- The list covers every table that references update_history_descriptors, directly or transitively, in all migrations:
--  - the update history tables, including the *_legacy tables that V085 renamed and the partitioned tables it added
--    (truncating a partitioned table also truncates its partitions),
--  - the incremental ACS snapshot tables of V060.

DO $$
DECLARE
    other_descriptors TEXT;
BEGIN

select string_agg(distinct coalesce(store_name, '<null>'), ', ') into other_descriptors
from update_history_descriptors
where store_name is null
   or store_name not in ('DbValidatorStore', 'DbUserWalletStore', 'DbExternalPartyWalletStore');

IF other_descriptors IS NULL THEN
    RAISE NOTICE 'Truncating update history tables as only validator app descriptors are present.';
    TRUNCATE TABLE
        update_history_descriptors,
        update_history_last_ingested_offsets,
        update_history_backfilling,
        update_history_transactions,
        update_history_creates,
        update_history_exercises,
        update_history_assignments,
        update_history_unassignments,
        update_history_transactions_legacy,
        update_history_creates_legacy,
        update_history_exercises_legacy,
        update_history_assignments_legacy,
        update_history_unassignments_legacy,
        acs_incremental_snapshot,
        acs_incremental_snapshot_data_next,
        acs_incremental_snapshot_data_next_v2;
ELSE
    RAISE NOTICE 'This is not (only) the validator app, NOT truncating update history tables. Other descriptors: %', other_descriptors;
END IF;

END $$;
