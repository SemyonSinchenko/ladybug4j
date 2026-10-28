# Proposal

Depends on: archived stages 01–21.

## Why

Semantic behavior should be pinned by self-contained unit tests, with native-captured
expectations reserved for format, storage, and a small end-to-end compatibility suite.

No JUnit test in `check` spawns `lbug_cli` or loads `liblbug` today, but nothing
enforces that. The `check` task itself does not meet the rule either: the catalog and
mid-scale fixture verifiers (`checkCatalogFixtures`, `checkMidScaleFixture`) run
`lbug_cli --version` whenever a local oracle cache exists. The tests also don't record
which tier each one belongs to. The real coupling is that every execution test needs a
native-built database file.

## What Changes

- Classify every test class as:
  - **unit**: self-contained data, hand-checked expectations;
  - **golden**: Java-produced snapshot;
  - **compatibility**: native-captured expectations.

  For each class, record which native fixture it needs and why. Write the result to
  `inventory.md` in this change directory.
- Add an architecture test that fails if code reachable from `check` tests starts an
  OS process or loads a native library other than the JDK's. Fixture regeneration
  stays behind explicit opt-in Gradle tasks.
- Make every fixture verifier that `check` depends on run offline: the catalog and
  node-scan `--check` paths stop executing the cached oracle binary and verify it only
  by release-asset SHA-256; the `--version` identity check stays in the opt-in
  generation path. A build-level check fails if a `check` dependency is a verifier
  whose recorded command can reach the oracle.
- Mark the tests that change 53 migrates onto the in-memory sources from change 52.
- Name the compatibility suite that remains permanent: format, codecs, CSR, indexes,
  catalog, and a bounded end-to-end query set.

## Non-goals

Writing native-format files from Java (rejected: it would test our reading of the
format against our own writing of it); deleting compatibility tests.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `project/baseline`: test tiers and the native-process gate.

## Impact

One new architecture test, an inventory, offline-only `--check` paths in two
fixture tools (`tools/generate-catalog-fixtures.py`, `tools/generate-node-scan-fixtures.py`),
the build check that guards them, and the `ctypes` C API layouts of `tools/lbug_oracle.py`
moved into a worker-only `tools/lbug_capi.py`. That last move lets the parser, binder,
optimizer, expression, and pipeline verifiers import their generator without importing
`ctypes`. No production code changes.
