# Proposal

Depends on: 100-default-to-interpreted-execution.

## Why

Semantic tests for planner, optimizer, expressions and operators should not need
native database files. There is no Java writer for the native format, and there must
not be one: it would test our reading of the format against our own writing of it.
Test data must therefore come in behind the scan contracts instead.

## What Changes

- A test-only in-memory node and relationship table source in a `testFixtures`
  source set:
  - columns are built from Java arrays (with nulls) and CSR from edge lists;
  - it implements the same scan, CSR and index contracts the storage layer provides;
  - catalog entries are built in code.
- Builders are small and readable, so a unit test states its data inline.
- The source never writes native-format bytes and is not on the production classpath.
- **Tests** for the source itself: contract conformance against a native fixture of
  the same data, once, as a compatibility test.

## Non-goals

Migrating existing tests (change 117).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `project/baseline`: test tiers; unit tests use in-memory sources.

## Impact

Test fixtures in `storage`, `catalog`, and `processor`.
