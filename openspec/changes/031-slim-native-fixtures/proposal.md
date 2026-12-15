# Proposal

Depends on: 002-split-test-tiers-and-fix-flaky-tests.

Status: draft stub, split from change 002 on 2026-12-13; scope to be designed. Not placed in the order
table yet.

## Why

`fixtures/native-v49` is 232.8 MB in 860 tracked files (no LFS), most of the repository's size. An
inventory of 2026-12-13 found:

- 37 corrupt negatives (42.3 MB) are whole copies of their base files with 1 to 9 bytes changed in place
  (csr 7 of 1 byte; node-scan 1, 1, 8, 1; catalog mostly 1, three of 4-5; index 12 of 1-9 bytes). Their
  manifests already record each mutation (`offset`, old and new bytes), and node-scan has nine negatives
  applied at test time from the manifest (`appliedAtTestTime`), with no committed file.
- Every capture has three renderings: `X.raw.txt` (177 files, 11.5 MB), `X.txt` (normalized, 11.4 MB) and
  `X.expected.json` (170 files, 22.5 MB, pretty-printed). Java tests parse `.txt` and `.expected.json`;
  `.raw.txt` files are only hash-pinned (`CsrFixtureManifestTest`, `checkCatalogFixtures`) and parsed by the
  node-scan generator's `--check`.
- `expression-fixture-manifest.json` (5.1 MB) is the offline checker's source of truth for
  `expression-cases.tsv`; no Java test reads it.
- `mid-scale-db` (48.7 MB) serves six storage and five `main` tests, several of them allocation or JIT
  tests now in `slowCheck`.
- `generate-node-scan-fixtures.py --check` and `generate-csr-scan-fixtures.py --check` run in no gate.

## What Changes

- Negatives become patch records applied into a temporary copy at test time, as node-scan's test-time
  negatives are; generators, `--check` modes and the Java readers (`IndexFixtures`, `CsrNegativeTest`,
  `NodeScanNegativeTest`, `NativeCatalogComparisonTest`) follow.
- One capture rendering for tests plus the hash of the raw capture in the manifest; drop the other files.
- Decide whether the expression manifest body can shrink to provenance and hashes.
- Decide whether `mid-scale-db` is generated on demand for `slowCheck`.
- Wire the node-scan and csr-scan `--check` modes into a gate, or record why not.

## Non-goals

Changing what any fixture proves; regenerating native databases.

## Impact

`fixtures/native-v49/**`, `tools/generate-*-fixtures.py`, storage and main test fixtures and readers,
`build.gradle.kts` checks, testing/storage-fixtures.
