#!/usr/bin/env bash

# Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
# SPDX-License-Identifier: Apache-2.0

set -uo pipefail

out="$1"
interval="${2:-1}"

export PGHOST="${POSTGRES_HOST:-localhost}" PGPORT="${POSTGRES_PORT:-5432}" PGUSER="${POSTGRES_USER:-postgres}" PGPASSWORD="${POSTGRES_PASSWORD:-postgres}" PGDATABASE=postgres PGCONNECT_TIMEOUT=5 PGAPPNAME=postgres-sampler PGOPTIONS="-c statement_timeout=5000"

psql -X -q -c "ALTER SYSTEM SET track_io_timing = on" -c "ALTER SYSTEM SET track_wal_io_timing = on" -c "ALTER SYSTEM SET log_lock_waits = on" -c "ALTER SYSTEM SET log_min_duration_statement = 500" -c "ALTER SYSTEM SET log_checkpoints = on" -c "ALTER SYSTEM SET log_autovacuum_min_duration = 500" -c "SELECT pg_reload_conf()" > /dev/null 2>&1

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

read -r -d '' kernel_sql <<'SQL'
CREATE TEMP TABLE k(l text);
COPY k FROM PROGRAM 'for d in /proc/[0-9]*; do p=${d#/proc/}; read s < $d/stat 2>/dev/null || continue; set -- $s; w=; read w < $d/wchan 2>/dev/null; echo "$p $3 $w"; done';
SELECT to_char(clock_timestamp() AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'), 'kernel', coalesce(a.backend_type, '-'), split_part(k.l, ' ', 2), coalesce(nullif(split_part(k.l, ' ', 3), ''), '-'), coalesce(a.wait_event_type || ':' || a.wait_event, '-'), count(*)::text, ''
FROM k LEFT JOIN pg_stat_activity a ON a.pid = split_part(k.l, ' ', 1)::int
WHERE split_part(k.l, ' ', 2) = 'D' OR a.wait_event_type IN ('IO', 'LWLock')
GROUP BY 3, 4, 5, 6;
SQL

utc_now() {
  date -u +%Y-%m-%dT%H:%M:%S.%N | cut -c1-23
}

priv_cat() {
  cat "$1" 2>/dev/null || sudo -n cat "$1" 2>/dev/null
}
declare -A jvm_seen
printf '%s\tsampler-id\t%s\tptrace_scope=%s\tsudo=%s\n' "$(date -u +%FT%T.%3N)Z" "$(id 2>&1 | tr '\n' ' ')" "$(cat /proc/sys/kernel/yama/ptrace_scope 2>&1)" "$(sudo -n true 2>&1 && echo ok)" >> "$out"
job_cgroup="/sys/fs/cgroup$(sed -n 's/^0:://p' /proc/self/cgroup 2>/dev/null)"

proc_line() {
  local now
  now="$(utc_now)Z"
  printf '%s\tnode-io-pressure\t%s\n' "$now" "$(tr '\n' ' ' 2>/dev/null < /proc/pressure/io)"
  printf '%s\tnode-memory-pressure\t%s\n' "$now" "$(tr '\n' ' ' 2>/dev/null < /proc/pressure/memory)"
  printf '%s\tjob-io-pressure\t%s\n' "$now" "$(tr '\n' ' ' 2>/dev/null < "$job_cgroup/io.pressure")"
  printf '%s\tjob-cpu-pressure\t%s\n' "$now" "$(tr '\n' ' ' 2>/dev/null < "$job_cgroup/cpu.pressure")"
  printf '%s\tjob-memory-pressure\t%s\n' "$now" "$(tr '\n' ' ' 2>/dev/null < "$job_cgroup/memory.pressure")"
  printf '%s\tjob-cpu-stat\t%s\n' "$now" "$(tr '\n' ' ' 2>/dev/null < "$job_cgroup/cpu.stat")"
  printf '%s\tjob-cgroup\t%s\t%s\n' "$now" "$job_cgroup" "$(tr '\n' ' ' 2>/dev/null < "$job_cgroup/cpu.max")"
  printf '%s\tnode-stat\t%s\n' "$now" "$(grep -E '^(cpu|procs_blocked|procs_running|ctxt) ' /proc/stat | tr '\n' ' ')"
  printf '%s\tnode-cpu-pressure\t%s\n' "$now" "$(tr '\n' ' ' 2>/dev/null < /proc/pressure/cpu)"
  printf '%s\tnode-dirty\t%s\n' "$now" "$(grep -E '^(Dirty|Writeback):' /proc/meminfo | tr -s ' ' | tr '\n' ' ')"
  printf '%s\tnode-vmstat\t%s\n' "$now" "$(grep -E '^(nr_dirty|nr_writeback|nr_dirty_threshold|nr_dirty_background_threshold|nr_dirtied|nr_written|nr_free_pages|allocstall_normal|allocstall_movable|pgsteal_direct|compact_stall) ' /proc/vmstat 2>/dev/null | tr '\n' ' ')"
  for p in $(pgrep -f CantonCommunityApp); do
    printf '%s\tjvm-threads\t%s\t%s\n' "$now" "$p" "$(for t in /proc/"$p"/task/*; do read -r s < "$t/stat" 2>/dev/null || continue; s=${s##*) }; w=-; read -r w < "$t/wchan" 2>/dev/null; echo "${s%% *}:${w:--}"; done | sort | uniq -c | tr -s ' \n' ' ')"
  done
  for p in $(pgrep -f 'java|CantonCommunityApp'); do
    if [ -z "${jvm_seen[$p]:-}" ] && [ -r "/proc/$p/maps" ]; then
      jvm_seen[$p]=1
      printf '%s\tjvm-shared-maps\t%s\t%s\n' "$now" "$p" "$(awk '$2 ~ /s/ && $6 ~ /^\// {print $2 ":" $6}' "/proc/$p/maps" 2>/dev/null | sort -u | tr '\n' ' ')"
    fi
    for t in /proc/"$p"/task/*; do
      read -r s < "$t/stat" 2>/dev/null || continue
      s=${s##*) }
      [ "${s%% *}" = D ] || continue
      sc=- a1=- w=- tgt=-
      read -r sc a1 _ <<< "$(priv_cat "$t/syscall")"
      read -r w < "$t/wchan" 2>/dev/null
      case "$a1" in 0x*) tgt=$(readlink "/proc/$p/fd/$((a1))" 2>/dev/null) ;; esac
      printf '%s\tjvm-blocked\t%s\t%s\t%s\tsyscall=%s\t%s\t%s\n' "$now" "$p" "$(cat "$t/comm" 2>/dev/null)" "${w:--}" "$sc" "${tgt:--}" "$(priv_cat "$t/stack" | head -n 12 | awk '{print $2}' | tr '\n' ' ')"
    done
  done
  for f in /proc/fs/jbd2/*/info; do
    [ -r "$f" ] && printf '%s\tjbd2\t%s\t%s\n' "$now" "$(basename "$(dirname "$f")")" "$(tr -s ' ' < "$f" | tr '\n' ' ')"
  done
}

for k in dirty_ratio dirty_background_ratio dirty_bytes dirty_background_bytes dirty_expire_centisecs dirty_writeback_centisecs; do
  printf '%s\tvm-setting\t%s\t%s\n' "$(utc_now)Z" "$k" "$(cat /proc/sys/vm/$k 2>/dev/null)" >> "$out"
done
mount > "${out%.tsv}-mounts.txt" 2>/dev/null
psql -X -A -t -c "SHOW data_directory" -c "CREATE TEMP TABLE m(l text)" -c "COPY m FROM PROGRAM 'cat /proc/self/mountinfo; df -P \"\$PGDATA\" /var/lib/postgresql 2>&1; id; uname -a'" -c "SELECT l FROM m" > "${out%.tsv}-postgres-mounts.txt" 2>&1

n=0
while true; do
  start=$(date +%s%N)
  if (( n++ % 30 == 0 )); then
    timeout 10 psql -X -A -t -F $'\t' -c "SELECT to_char(clock_timestamp() AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.MS\"Z\"'), 'db-size', count(*), sum(pg_database_size(oid)) FROM pg_database" -c "SELECT to_char(clock_timestamp() AT TIME ZONE 'UTC', 'YYYY-MM-DD\"T\"HH24:MI:SS.MS\"Z\"'), 'settings', current_setting('fsync'), current_setting('synchronous_commit')" >> "$out" 2>/dev/null
  fi
  proc_line >> "$out"
  awk -v t="$EPOCHREALTIME" '$3 ~ /^nvme0n[0-9]+(p1)?$/ { $1 = ""; $2 = ""; print t "\t" substr($0, 3) }' /proc/diskstats >> "${out%.tsv}-diskstats.tsv"
  timeout 10 psql -X -A -t -F $'\t' -c "$sample_sql" >> "$out" 2>/dev/null
  status=$?
  timeout 10 psql -X -q -A -t -F $'\t' <<< "$kernel_sql" >> "$out" 2>/dev/null
  printf '%s\tsample\texit=%s\tms=%s\n' "$(utc_now)Z" "$status" "$((($(date +%s%N) - start) / 1000000))" >> "$out"
  sleep "$interval"
done
