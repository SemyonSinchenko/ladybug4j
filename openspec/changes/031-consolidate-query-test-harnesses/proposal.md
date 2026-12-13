# Proposal

Depends on: 002-split-test-tiers-and-fix-flaky-tests.

Status: draft stub, split from change 002 on 2026-12-13; scope to be designed. Not placed in the order
table yet.

## Why

- 40 `*QueriesTest` classes in `main` (15,154 lines) each declare their own catalog and row assertions;
  16 copies of an `assertRows` helper exist.
- Binder (13k main lines) has 300 test lines in its own module and optimizer (7.2k) has 26: their tests
  live in `main` only because `TestCatalog` and `InMemoryTables` are `main` test helpers, so every binder or
  planner test reruns with `main:test` (the largest test task) and compiles against everything.
- Three readers parse the native oracle corpora.

## What Changes

- A data-driven query corpus (query, in-memory tables, expected rows or error class and diagnostic id)
  run against in-memory sources at one and several workers and in each execution mode, replacing the
  hand-written `*QueriesTest` harnesses where a case needs no custom assertion; one shared row assertion.
- Binder and planner tests next to their modules through `testFixtures` of `catalog` and `processor`;
  architecture scanners out of `main:test`.
- One oracle-corpus reader.

## Non-goals

Dropping coverage: every moved case keeps its expected result; tests with custom assertions stay code.

## Impact

`main`, `binder`, `planner`, `optimizer`, `catalog` and `processor` test source sets; project/test-policy.
