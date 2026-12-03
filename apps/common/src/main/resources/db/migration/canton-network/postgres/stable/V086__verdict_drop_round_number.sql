-- Dropping the row number for all verdicts, as we found that rolling
-- out this feature adds too high technical uncertainty wrt
-- determinism of BFT reads from Scan's endpoints and bulk storage.
alter table scan_verdict_store
    drop column round_number;
