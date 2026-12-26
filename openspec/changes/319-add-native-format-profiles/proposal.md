# Proposal

Depends on: 017-add-storage-provider-spi.

Status: draft stub from the 2026-12-11 reset; scope to be designed.

## Why

The engine reads exactly storage version 49. Users have databases written by older releases, and
upstream moves on (upstream main was at storage version 53 in the 2026-11-20 audit; the maintainer
reported storage version 55 in `src/include/storage/storage_version_info.h` on upstream main on
2026-12-26 and asked to move to a newer release before the competitor matrix (324), "probably v50";
the target tag is the newest released tag whose oracle binary exists, verified here):

- Released storage versions are 39, 40, 41, 42, 43, 47 and 49; 44-46 and 48 never shipped (read from
  `storage_version_info.h` at each tag of the `ladybug/` checkout; recorded in
  `fixtures/native-v49/provenance/version-47-to-49-source-audit.md`, re-verify per profile).
- `format/ladybug-profiles` forbids any v47 fixture or manifest. The maintainer asked to "purge all the
  signs of v47" on 2026-11-01; the spec enforces more than was asked, and change 88 D1 forbade
  version gates in decoders.
- Seeds exist: change 06's list of v41..v47 catalog field gates (change 06's design, see `openspec/history/decisions.md`), change 88's
  v47-to-v49 per-path diff table, native's version-gated deserialization
  (`src/main/database.cpp:204`, noted in 104.7), and
  `fixtures/native-v49/provenance/version-47-to-49-source-audit.md`.
- Whether to refuse or accept a WAL or shadow file of an older release was never decided; the
  maintainer noted native "silently rewrites and updates the db on first read" and was not sure
  what is correct (2026-11-01, 2026-11-03).
- Upstream commit `e38232146` (after `v0.22.1`) fixes a hash-index checkpoint defect that can make
  slots written by `v0.22.1` miss primary-key lookups. Ladybug4j reads the slots as native does
  and inherits the miss; a rebuilt index would not. Found by an upstream drift scan, recorded only
  in agent notes; to be verified and recorded with a repro.
- Timestamp and DECIMAL(10..18) primary keys work through the native index end to end (change 124
  I9/I12), but the spec admits only INT64 and SERIAL keys; the contract's index key table (INT64,
  DATE, STRING) disagrees with `storage/native-ladybug` (SERIAL accepted).

## What Changes

- A format profile per released storage version, each pinned to a tag, its released binary
  (asset URL and SHA-256) and a small fixture corpus: 43, 47 and 49 first, then 39-42, then forward
  versions (0.23+, storage 53) as they ship. The v49 corpus is 232.7 MB before 002's cleanup;
  further profiles get small generated databases, not copies of that corpus.
- One profile table (header format, magic, geometry, catalog-frame deltas, WAL grammar, codec set,
  index layouts) instead of one `STORAGE_VERSION`; the contract edit in `NativeFormat.java` is the
  maintainer's.
- Remove the native-v49 ban on v47 fixtures; allow version gates in decoders, driven by the profile.
- WAL strictness per profile, decided with the maintainer.
- Record and test the hash-index checkpoint defect; prefer the rebuilt index where a profile is
  affected, and say so in access-path disclosure.
- Timestamp and DECIMAL(10..18) primary keys through the native index; other key types only where
  verified per profile. Resolve the key-table disagreement.
- STRING (overflow file) and DATE primary keys and narrow integer keys through the native hash index
  where verified (10 D3, 121 P6); today they are rebuilt on every cold open or scanned.
- Zone maps for floating (IEEE comparison, 135.17), string and 128-bit columns where the profile
  verifies the statistics (126 D4).
- Prebuilt benchmark databases are accepted at their own version instead of being converted to v49.

## Non-goals

- Writing or upgrading files; WAL replay. Profiles for unreleased versions.

## Capabilities

### Modified Capabilities
- `format/ladybug-profiles`: the profile table and per-profile accept rules.
- `storage/native-ladybug`: version-gated decoding, index defect handling, key matrix.
- `storage/snapshot-consistency`: per-profile WAL and shadow strictness.
- `testing/storage-fixtures`: one small corpus per profile.
- `benchmark/workloads`: prebuilt database acceptance.

## Impact

`common` (`NativeFormat` contract, maintainer edit), `storage`, `catalog`, `fixtures` (per-profile
layout), `tools/*.py` fixture generators, `benchmark` dataset tooling.
