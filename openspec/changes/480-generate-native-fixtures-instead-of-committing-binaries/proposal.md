# Proposal: Generate native fixtures instead of committing binaries

Status: draft stub (maintainer's request, 2026-12-30). Not placed in the order table. One shared
decision for every committed binary file; overlaps draft 335 (slim native fixtures), whose open
items it would absorb.

## Why

The repository commits 220 binary files (git's view: a NUL byte in the first 8,000 bytes),
pinned since 2026-12-30 in `binary-files.sha256` by change 481. Almost all are native Ladybug
`v0.22.1` artefacts under `fixtures/native-v49/` (databases, catalogs, WAL files, primitive
encodings and hand-corrupted negatives), plus `benchmark/harness/fixtures/data/small_db*`, the
Gradle wrapper jar and a Bolt test keystore. The maintainer does not want opaque binaries in an
open-source repository, first of all for security: a reviewer cannot read what a changed binary
contains, and the engine parses these bytes as hostile input in tests.

## What Changes (to be designed)

- Per fixture database: the committed inputs only (CSV or a seeded generator, DDL, `COPY`
  script, fixture manifest). A dedicated Gradle task (with a `make` target) builds the databases
  into a cache under `build/` with the pinned released `lbug_cli`/`liblbug`, downloaded and
  checked by SHA-256 as `tools/lbug_oracle.py` does today.
- The central conflict to decide: requirement "Native oracle stays out of the gates"
  (`project/build`) and AGENTS.md forbid `check` from running the oracle, while storage and main
  tests read these databases. Options:
  1. a pre-step outside `check` (CI job and `make fixtures`) that builds the cache, keyed by the
     hash of its inputs and the oracle asset; `check` fails with that command when it is missing;
  2. keep committing databases, but only ones whose generator reproduces every recorded fact
     (bytes differ: regeneration changes the page-zero database ID, per the optimizer fixture
     manifest), with the generator's `--check` in CI;
  3. a pure-Java writer of the native format for test databases (large; a second implementation
     of the format, against "native is the oracle").
- Negatives and primitive encodings: patch records or byte specifications in manifests, applied
  at test time to a generated base (draft 335's first item; node-scan already does this).
- `gradle-wrapper.jar`: verify it against the Gradle distribution checksum
  (`distributionSha256Sum` and wrapper validation in CI) rather than remove it.
- The Bolt test keystore: generate it at test time with the JDK.
- `benchmark/harness/fixtures/data/small_db*`: as the fixture databases.

## Evidence to collect

Fixture count and size per kind (335's inventory of 2026-12-13 is stale), the build time of every
database with the released `lbug_cli`, and which tests can move to in-memory test sources.

## Capabilities

`project/build` (the oracle-in-gates requirement), `testing/storage-fixtures`,
`storage/native-ladybug` (fixture manifests), the fixture generators under `tools/`.
