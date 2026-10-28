# Proposal

Depends on: archived stages 01–21.

## Why

Semantic behavior should be pinned by self-contained unit tests, with native-captured
expectations reserved for format, storage, and a small end-to-end compatibility suite.

No test in `check` spawns `lbug_cli` or loads `liblbug` today, but nothing enforces
that. The tests also don't record which tier each one belongs to. The real coupling
is that every execution test needs a native-built database file.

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

One new architecture test and an inventory. No production code changes.
