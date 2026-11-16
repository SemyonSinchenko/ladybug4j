# Proposal

Depends on: 145-add-temporal-functions (the absorbed scan-predicate gate of the former change 146 is answered by the fourth checkpoint, change 135).

## Why

Change 26 listed the semantic tests that depend on native fixtures only for convenience. They should become self-contained unit tests.

## What Changes

- Migrate the listed binder, expression, optimizer and operator tests onto in-memory
  sources, with hand-checked expected values.
- Keep native-captured expectations only where the native behavior is the open
  question: error text, null ordering, overflow, and the compatibility suite.
- Move optimizer and binder tests from `main` into their own modules where the
  dependency direction allows.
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
