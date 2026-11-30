-- Copyright (c) 2026 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
-- SPDX-License-Identifier: Apache-2.0

-- The format of votes_store_results.choice_result (see DbVotesStore.ChoiceResultFormat):
--   0: the compact JSON of the Java codegen. Whether trailing optional fields without a value are included
--      depends on the version of the app that wrote the row, so the JSON of the same vote can differ across SVs.
--      Written by apps before this migration, and by V084__votes_store_from_txlog.sql.
--   1: the JSON of the JSON Ledger API, with trailing optional fields without a value omitted
--      (ValueJsonCodecTranscode). Independent of the version of the app that wrote the row.
--   2: like 0, but the result could not be converted to 1.
-- VotesStoreTranscodeTrigger rewrites the rows of format 0 to format 1.
-- The default applies to the existing rows. This app version writes all new rows in format 1.
-- Adding a column with a constant default does not rewrite the table.
alter table votes_store_results
    add column choice_result_format smallint not null default 0;
