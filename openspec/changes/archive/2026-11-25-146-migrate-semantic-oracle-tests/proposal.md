# Proposal

Depends on: 145-1-add-relation-predicates-to-extends (its predecessor in the order); 101-add-in-memory-test-sources (the in-memory sources and the fixture-reader check). The absorbed scan-predicate gate of the former change 146 is answered by the fourth checkpoint, change 135.

## Why

Change 26 listed the semantic tests that depend on native fixtures only for convenience. They should become self-contained unit tests.

## What Changes

- Migrate the listed binder, expression, optimizer and operator tests onto in-memory
  sources, with hand-checked expected values.
- Keep native-captured expectations only where the native behavior is the open
  question: error text, null ordering, overflow, and the compatibility suite.
- Move optimizer and binder tests from `main` into their own modules where the
  dependency direction allows. No test qualifies: every bind passes the `processor`
  constant evaluator (design D7). They stay in `main` and bind against catalogs built in code.
- Extend the fixture-reader check to `main`: a `main` test may read native fixtures only
  for a permanent-suite area or a named storage reason.
- No assertion is weakened. Every migrated test must fail on the same mutations as
  before, which is spot-checked by reverting one known fix per migrated group.

## Non-goals

New behavior.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `project/baseline`: compatibility suite scope.

## Impact

Tests only.
