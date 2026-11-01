# Proposal

Depends on: 71-decide-wal-replay, 88-retarget-native-v0-22-1, 27-add-jmh-jfr-harness.

## Why

The engine has only been exercised on fixtures of at most 48 MB and about 3 node
groups. The maintainer needs a realistic database for their own end-to-end
measurements. A realistic database also brings scale and storage risks forward:
long strings, many node groups, and large CSR regions.

## What Changes

- A reproducible script builds LDBC SNB SF0.1 (and optionally SF1) from the LDBC Council
  source with the pinned native `v0.22.1` release binary.
  - It checkpoints, verifies there are no WAL or shadow files, and records hashes in a
    manifest.
  - Databases are not committed; the manifest and script are.
- Optional pinned downloads of datasets published by the Ladybug project on Hugging Face
  (for example `ladybugdb/lsqb-sf1`) for the maintainer's own measurements:
  - each is pinned by dataset revision and file SHA-256 in the manifest;
  - rebuilding from the published Parquet sources with the pinned binary is preferred
    over a prebuilt database file;
  - a prebuilt file is accepted only if its header storage version matches the target
    and no WAL or shadow file is present; otherwise the script refuses;
  - downloads are never committed and never used by `check`.
- A compatibility check runs all 30 LDBC regression queries on SF0.1 against native
  results captured by the same script. Tie sets are accepted per change 45. A query that
  fails at this scale is listed as a known failure that names its follow-up change.
- `profileQuery` (change 27) smoke profiles of those queries, as a local smoke run whose results stay in `.agents-memory/` (never
  committed).
- Any storage failure at this scale is reported as its own follow-up change with a
  minimal fixture. It is not patched inside this change.

## Non-goals

Full warm/cold benchmark matrices (maintainer-run); SF1 in CI.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `benchmark/perf-harness`: dataset build and the regression query set.

## Impact

`benchmark/` scripts and manifests.
