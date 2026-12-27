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

## Blocked: maintainer decisions needed (autonomous run, 2026-12-27)

The autonomous run of 2026-12-27 stopped this change before implementation, because its core needs
the human-owned contract and two decisions only the maintainer can take:

1. **Contract edit.** `format/ladybug-profiles` "Accepted storage profiles" requires that the
   provider accept "exactly the storage profiles listed in the contract native format table" and
   that "every version, magic, geometry, and platform check SHALL compare against the contract
   constants, never a reader's own copy". `NativeFormat.java` holds one `NATIVE_TAG = "v0.22.1"`
   and one `STORAGE_VERSION = 49L`, and AGENTS.md forbids editing the contract without the
   maintainer. Every profile beyond 49 therefore needs the maintainer's edit first. Suggested shape
   (enums and records only, as the contract rules require): an enum `StorageProfile` with one row
   per accepted profile (tag, storage version, header format version, magic, page size, node-group
   rows, chunked-node-group rows), the existing scalar constants kept as the v49 row's values or
   replaced by reads of the row; the codec and index tables gain a "since profile" column only if a
   profile changes them.
2. **Which newer release.** Released tags and their storage versions, read from
   `src/include/storage/storage_version_info.h` at each tag on GitHub on 2026-12-27: `v0.22.3` 49
   (after `v0.22.1` only a WAL torn-tail read fix, `ec35ca5145`, and CI/version bumps; no format
   change), `v0.23.0`/`v0.23.1` 53, `v0.24.0`/`v0.24.1` 55 (newest, published 2026-12-23). There is
   no released storage version 50; "probably v50" (2026-12-26) matches no release. Each tag has 20
   release assets. Recommendation: a v55 profile (`v0.24.1`) first, since it is what new users
   write and what the competitor matrix (324) should compare against, then v53; keep v49 as the
   first profile and its corpus as is.
3. **WAL and shadow strictness of older profiles** (the open question of 2026-11-01/03 above).
   Recommendation: keep refusing pending WAL and shadow artifacts for every profile, since the
   engine never replays a WAL; revisit only with WAL replay.

Also verified: the hash-index checkpoint fix `e38232146` ("keep primary keys findable when one
checkpoint splits a slot twice") is in `v0.23.0` and later (202 commits ahead) and not in
`v0.22.3` (diverged), so every v49 file can carry the defect and v53/v55 files written by fixed
releases cannot. The v49 profile should prefer a rebuilt index once the defect has a repro.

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
