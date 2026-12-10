BEGIN
  DECLARE current_watermark_micros INT64;
  DECLARE current_watermark_ts TIMESTAMP;
  DECLARE max_available_timestamp TIMESTAMP;
  DECLARE max_closed_timestamp TIMESTAMP;

  {{createProdTable}}

  {{checkProdSchema}}

  -- 2. Create central watermark tracking table using INT64 (microseconds).
  -- It is append-only: each append adds a row and the watermark of a
  -- table is its MAX(last_watermark_time). The appends of all tables run
  -- at the same minute, and concurrent UPDATEs of this table fail with
  -- "Could not serialize access", where concurrent INSERTs don't.
  CREATE TABLE IF NOT EXISTS {{watermarksTable}} (
    table_name STRING,
    last_watermark_time INT64
  );

  -- 3. Initialize watermark to epoch zero (0 micros) if missing
  IF NOT EXISTS (
    SELECT 1 
    FROM {{watermarksTable}} 
    WHERE table_name = '{{tableName}}'
  ) THEN
    INSERT INTO {{watermarksTable}} 
    VALUES ('{{tableName}}', 0);
  END IF;

  -- 4. Get current scalar watermark in INT64 micros and convert to TIMESTAMP
  SET current_watermark_micros = (
    SELECT MAX(last_watermark_time) 
    FROM {{watermarksTable}} 
    WHERE table_name = '{{tableName}}'
  );

  SET current_watermark_ts = TIMESTAMP_MICROS(current_watermark_micros);

  -- 5. Fetch max available timestamp from staging WITH PARTITION PRUNING
  SET max_available_timestamp = COALESCE(
    (
      SELECT MAX({{recordTimestampExpr}}) 
      FROM {{stagingTable}} AS staging
      WHERE (
          staging._PARTITIONTIME >= TIMESTAMP_SUB(current_watermark_ts, INTERVAL 3 HOUR)
          OR staging._PARTITIONTIME IS NULL
        )
    ),
    -- Fall back to current_watermark_ts if no new data arrived in the last 3 hours
    current_watermark_ts
  );

  -- Subtract 1 hour to safely close the ingestion window
  SET max_closed_timestamp = TIMESTAMP_SUB(max_available_timestamp, INTERVAL 1 HOUR);

  -- 6. Filter incremental data with Primary Key Deduplication & Partition Pruning
  CREATE TEMP TABLE temp_incremental AS (
    SELECT
      {{stagingColumns}},
      {{recordDateExpr}} AS record_date
    FROM {{stagingTable}} AS staging
    WHERE (
        -- Cost control: Scan 3-hour partition window
        staging._PARTITIONTIME >= TIMESTAMP_SUB(current_watermark_ts, INTERVAL 3 HOUR)
        -- Streaming buffer protection for recent arrivals
        OR staging._PARTITIONTIME IS NULL
      )
      AND {{recordTimestampExpr}} > current_watermark_ts
      AND {{recordTimestampExpr}} <= max_closed_timestamp
    -- Primary Key Deduplication
    QUALIFY ROW_NUMBER() OVER (
      PARTITION BY {{primaryKeyExpr}}
      ORDER BY 
        staging.datastream_metadata.source_timestamp DESC,
        staging.datastream_metadata.change_sequence_number DESC
    ) = 1
  );

  -- 7. Perform append and advance watermark if valid new records exist,
  -- in one transaction: if the script fails after appending, e.g. on
  -- the watermark, the append must not be committed, or the next run
  -- appends the same rows again
  BEGIN TRANSACTION;

  IF EXISTS (SELECT 1 FROM temp_incremental) THEN

    -- by column name: columns added to production since it was
    -- created come after record_date
    INSERT INTO {{prodTable}} (
      {{columns}},
      record_date
    )
    SELECT
      {{columns}},
      record_date
    FROM temp_incremental;

    -- past the current watermark, as temp_incremental has rows
    -- between the two
    INSERT INTO {{watermarksTable}} (table_name, last_watermark_time)
    VALUES ('{{tableName}}', UNIX_MICROS(max_closed_timestamp));

  END IF;

  COMMIT TRANSACTION;
END;