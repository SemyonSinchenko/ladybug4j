# Proposal

Status: draft stub from change 019 (2026-12-25), which left the REWRITE function kind closed.

Depends on: 019-add-aggregate-and-table-function-spi.

## Why

`id()`, `length()` and `cost()` bind as rewrites through `RewriteFunctionSet` and binder code
(change 118); native rewrites such as `START_NODE`, `END_NODE` and `ROWID` are still rejected. A
REWRITE kind in the function SPI would let a library add bind-time rewrites without binder code.

## What Changes

- A public rewrite definition: argument types and a rewrite from bound arguments to a bound
  expression over existing functions, with the binder's checks on the result.
- The built-in rewrites registered through it; the rejected native rewrites added where their
  semantics are verified at the tag.

## Capabilities

### Modified Capabilities
- `function/registry`, `binder/query-binding`.

## Impact

`function`, `binder`.
