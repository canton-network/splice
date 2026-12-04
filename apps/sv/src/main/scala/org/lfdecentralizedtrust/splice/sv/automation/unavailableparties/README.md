# Automatic unavailable parties detection

The SV app detects parties that make its delegate-based triggers fail and temporarily excludes them from their batches, so the rest of each batch is still processed.

## 1. How it works

### Detection

When a batch fails:

- **Unresponsive parties:** the party ids are parsed from the error and marked unavailable. The batch is retried without them.
- **Vetting errors:** the error does not name the party. `UnavailablePartiesDetector` sorts the batch by the stakeholders' lowest supported Amulet version, then halves it recursively until the failing sub-batch is a single contract. The non-DSO parties on that contract's lowest Amulet version are marked unavailable.

Note: Besides the built-in vetting error codes, `additionalUnavailablePartiesErrorIds` lets you add error codes that are handled the same way.
Any other error isolated to a single contract is counted as a task failure and no party is ignored.

When a batch succeeds, its parties are no longer marked unavailable.

### Storage

Unavailable parties are stored in `dso_unavailable_parties`, with primary key `(store_id, party)`. A party is ignored until `updated_at + ignore_duration`. Batch queries skip ignored parties.

### Backoff

| Event | Ignore duration |
|---|---|
| First failure | `baseIgnoreDuration` + random jitter < `baseIgnoreDurationJitter` |
| Each further failure after expiry | Previous duration × 2, no new jitter, capped at `maxIgnoreDuration` |

### Static party lists

Two config lists let operators override the automatic detection. The protected list makes sure that critical parties, such as SV parties, are never excluded.
The static ignore list excludes known problematic parties until they are removed from the config, without waiting for them to be detected or for their backoff to expire.

| List | Config | Behaviour |
|---|---|---|
| Protected | `protectedPartyIds` + the DSO party | Never marked unavailable. Rows already in the table are removed at startup. |
| Static ignore | `automation.ignoredPartyIds` | Always ignored: no backoff, never removed on success (sentinel `ignore_duration` of `Long.MaxValue` ns). Removing a party from the config releases it at the next startup. |

If a party is on both lists, protected wins and a warning is logged.

## 2. Configuration

### Feature flags

<!-- TODO(#6817): Update once the flags default to `true`. -->

Two feature flags control the feature, and both default to `false`.
`enable-persisted-unavailable-parties` persists unavailable parties in the database instead of in memory.
`enable-vetting-failure-batch-splitting` enables splitting a batch that fails because of a vetting error, and only takes effect when the first flag is also set.

```hocon
canton.sv-apps.sv.parameters.enabled-features {
  enable-persisted-unavailable-parties = true    # DB-backed list; otherwise the in-memory list is used
  enable-vetting-failure-batch-splitting = true  # ignored unless the flag above is also set
}
```

The integration tests enable both flags in `apps/app/src/test/resources/include/svs/_sv.conf`.
The cluster charts have no value for them; set them through the sv-app additional config (`ADDITIONAL_CONFIG_*`).

### Backoff

These parameters set how long an unavailable party is ignored (see [Backoff](#backoff) above). The values shown are the defaults.

```hocon
canton.sv-apps.sv.unavailable-parties-backoff-parameters {
  base-ignore-duration = 10m
  base-ignore-duration-jitter = 2m
  max-ignore-duration = 24h
}
```

### Party lists and additional error code ids

```hocon
canton.sv-apps.sv.protected-party-ids = ["party::1220..."]
canton.sv-apps.sv.automation.ignored-party-ids = ["party::1220..."]
canton.sv-apps.sv.additional-unavailable-parties-error-ids = ["INVALID_PRESCRIBED_SYNCHRONIZER_ID"]
```

The DSO party is always protected; don't add it. Both lists are read at startup, so restart the sv-app after changing them. Set them through the sv-app additional config.

## 3. Resetting the store

`unavailable-parties-store-descriptor-user-version` is unset by default. To reset the store, set it to a new value and restart the sv-app:

```hocon
canton.sv-apps.sv.unavailable-parties-store-descriptor-user-version = 1
```

At startup the sv-app:

1. Starts with a new `store_id` and an empty `dso_unavailable_parties` table.
2. Deletes the rows of older versions of the store.
3. Re-inserts the static-list parties. Failing parties are detected again as batches fail.

## 4. Metrics

All metrics are counters named `splice_sv_<name>_total` and labelled `trigger_name`.

| Name | Counts | Extra label |
|---|---|---|
| `batch_splits` | Failing batches that were split | |
| `party_exclusions` | Parties marked unavailable | `reason`: `unresponsiveness` / `vetting_error` |
| `unproductive_trigger_attempt` | Trigger attempts whose task failed or was skipped because of unavailable parties | |
| `unprocessed_contracts` | Contracts in those failed or skipped batches | |
| `task_failures` | Task failures unrelated to unavailable parties | `error_code` |

Reference: `docs/src/deployment/observability/metrics_reference` (source: `UnavailablePartiesMetrics.scala`).
