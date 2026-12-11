-- Copyright (c) 2026 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
-- SPDX-License-Identifier: Apache-2.0

-- The format of votes_store_results.choice_result, see DbVotesStore.ChoiceResultFormat.
-- The existing rows are in format 0, the compact JSON of the Java codegen.
-- Adding a column with a constant default does not rewrite the table.
alter table votes_store_results
    add column choice_result_format smallint not null default 0;
