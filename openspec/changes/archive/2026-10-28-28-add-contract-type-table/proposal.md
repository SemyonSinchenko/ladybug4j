# Proposal

Depends on: 25-analyze-refactoring-opportunities.

## Why

A maintainer should see in one file which types exist natively, which ones Ladybug4j
supports, and how each is laid out. Today `LogicalTypeId` lists the full native
vocabulary, while support is decided separately in `LogicalType`, the binder and
`UnsupportedTypes`. Agents can change any of these silently.

## What Changes

- A new `contract` package at the bottom of the dependency graph. Its exact
  module/package placement follows the change 25 report.
- **`Types.java`:** one enum written as a table. Each row is a logical type with its
  native ID, physical type, fixed width (or variable), alignment, Arrow type, and
  Ladybug4j support level (`IMPLEMENTED`, `PARTIAL` or `PLACEHOLDER`, the existing
  `SupportStatus` names published in `support-matrix.json`) together with the
  change that introduced that level.
- Existing type identity and support decisions move into this table, and callers
  read it. Native codes and names are unchanged and stay fixture-tested.
- **Human ownership:**
  - the file is listed in `contract/HUMAN_OWNED`;
  - `contract.sha256` is committed and checked by a test;
  - an architecture test checks that contract files contain only enums, records and
    `static final` constants.
- `support-matrix.json` type rows are generated from the table.

## Non-goals

New types; format constants (change 29); exhaustiveness enforcement (change 30).

## Capabilities

### New Capabilities
- `common/contract-surface`: the human-owned contract files and their guard tests.

### Modified Capabilities
- `architecture/ladybug-contracts`: type support is read from the contract table.

## Impact

Touches `common/types`, binder type-support checks, and the support-matrix
generator. Behavior is unchanged.
