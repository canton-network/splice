#!/usr/bin/env bash

# Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
# SPDX-License-Identifier: Apache-2.0

set -uo pipefail

out="$1"
interval="${2:-1}"

export PGHOST="${POSTGRES_HOST:-localhost}" PGPORT="${POSTGRES_PORT:-5432}" PGUSER="${POSTGRES_USER:-postgres}" PGPASSWORD="${POSTGRES_PASSWORD:-postgres}" PGDATABASE=postgres PGCONNECT_TIMEOUT=5 PGAPPNAME=postgres-sampler PGOPTIONS="-c statement_timeout=5000"

psql -X -q -c "ALTER SYSTEM SET track_io_timing = on" -c "ALTER SYSTEM SET track_wal_io_timing = on" -c "SELECT pg_reload_conf()" > /dev/null 2>&1

read -r -d '' sample_sql <<'SQL'
SELECT to_char(clock_timestamp() AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'), 'activity', backend_type, state, coalesce(wait_event_type, 'CPU'), coalesce(wait_event, '-'), count(*)::text, round(max(extract(epoch FROM clock_timestamp() - coalesce(query_start, backend_start)))::numeric, 3)::text
FROM pg_stat_activity
WHERE pid <> pg_backend_pid() AND (state IS DISTINCT FROM 'idle' OR backend_type <> 'client backend')
GROUP BY 3, 4, 5, 6
UNION ALL
SELECT to_char(clock_timestamp() AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'), 'io', object, context, sum(writes)::text, round(sum(write_time))::text, sum(fsyncs)::text, round(sum(fsync_time))::text
FROM pg_stat_io
GROUP BY object, context
HAVING sum(writes) > 0 OR sum(fsyncs) > 0
UNION ALL
SELECT to_char(clock_timestamp() AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'), 'checkpointer', num_timed::text || '/' || num_requested::text || '/' || num_done::text, buffers_written::text, round(write_time)::text, round(sync_time)::text, '', ''
FROM pg_stat_checkpointer
SQL

utc_now() {
  date -u +%Y-%m-%dT%H:%M:%S.%N | cut -c1-23
}

proc_line() {
  local now
  now="$(utc_now)Z"
  printf '%s\tnode-io-pressure\t%s\n' "$now" "$(tr '\n' ' ' 2>/dev/null < /proc/pressure/io)"
  printf '%s\tnode-memory-pressure\t%s\n' "$now" "$(tr '\n' ' ' 2>/dev/null < /proc/pressure/memory)"
  printf '%s\tjob-io-pressure\t%s\n' "$now" "$(tr '\n' ' ' 2>/dev/null < /sys/fs/cgroup/io.pressure)"
  printf '%s\tnode-dirty\t%s\n' "$now" "$(grep -E '^(Dirty|Writeback):' /proc/meminfo | tr -s ' ' | tr '\n' ' ')"
  printf '%s\tnode-vmstat\t%s\n' "$now" "$(grep -E '^(nr_dirty|nr_writeback|nr_dirty_threshold|nr_dirty_background_threshold|nr_dirtied|nr_written|nr_free_pages|allocstall_normal|allocstall_movable|pgsteal_direct|compact_stall) ' /proc/vmstat 2>/dev/null | tr '\n' ' ')"
  for f in /proc/fs/jbd2/*/info; do
    [ -r "$f" ] && printf '%s\tjbd2\t%s\t%s\n' "$now" "$(basename "$(dirname "$f")")" "$(tr -s ' ' < "$f" | tr '\n' ' ')"
  done
}

for k in dirty_ratio dirty_background_ratio dirty_bytes dirty_background_bytes dirty_expire_centisecs dirty_writeback_centisecs; do
  printf '%s\tvm-setting\t%s\t%s\n' "$(utc_now)Z" "$k" "$(cat /proc/sys/vm/$k 2>/dev/null)" >> "$out"
done
mount > "${out%.tsv}-mounts.txt" 2>/dev/null

while true; do
  start=$(date +%s%N)
  proc_line >> "$out"
  timeout 10 psql -X -A -t -F $'\t' -c "$sample_sql" >> "$out" 2>/dev/null
  status=$?
  printf '%s\tsample\texit=%s\tms=%s\n' "$(utc_now)Z" "$status" "$((($(date +%s%N) - start) / 1000000))" >> "$out"
  sleep "$interval"
done
