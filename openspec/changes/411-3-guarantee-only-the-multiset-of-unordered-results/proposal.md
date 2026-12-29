# Proposal: Guarantee only the multiset of unordered results

Status: draft stub. Codegen block, part 3 of 11 (split out of the former draft 413, whose spec delta
it carries). A contract change that parts 7, 8 and 9 rely on, done early so that tests move to
multiset comparison once.

## Why

The main spec `processor/pipeline-runtime` "Result ordering" promises that with one worker a result
lists rows in source morsel order and that repeated runs give the same order (scenario
"Single-worker determinism"). Run-time choices break that: a measured probe order (part 9), an extend
variant that emits neighbours in another order (part 8), or a per-morsel switch between variants that
order their output differently (part 7). The maintainer decided on 2026-12-28 that row order is not
guaranteed without an ordering operator, even with one worker; on 2026-12-29 they confirmed
that the scenario "Single-worker determinism" is relaxed.

Row order also reaches some result values: which rows a `LIMIT` or `SKIP` without a total order
below it keeps, the element order of `COLLECT`, and the last digits of `SUM` and `AVG` over floating
values. With several workers this is already so; the delta names them so that the promise is not
wider than the engine can keep.

## What Changes

- The delta in `specs/` relaxes the order promises (maintainer decision of 2026-12-29, "Single-worker
  determinism" is relaxed):
  - `processor/pipeline-runtime`: "Result ordering" is replaced by "Unordered result rows" (only the
    multiset of rows without an ordering operator, with any number of workers; order-dependent values
    may differ, each being one that some order of the input rows gives) and "Ordered result rows"
    (unchanged promise below an order-by). "Early completion results and resources" is replaced by
    "Results and resources after early completion": a limit's rows are a sub-multiset of the
    unlimited plan's, no longer its first rows in order. The requirements are replaced rather than
    modified because a modified requirement cannot drop a scenario.
  - `processor/order-by` "Tie contract": repeated one-worker runs may arrange tied rows differently.
- Unchanged: operator contracts stated over a given input order, such as `COLLECT` keeping its input
  order with one worker and floating `SUM` adding in scan order (`processor/hash-aggregate`). They
  describe what the operator does with the rows it receives, not the order in which a query feeds
  them.
- Audit: search the main specs, fixtures, goldens and tests for results that depend on row order
  beyond the row list itself, and for tests that compare unordered results as ordered lists under one
  worker. Those compare multisets, or pin the variant through internal execution options.
- Native-captured compatibility expectations that compare unordered rows in order are compared as
  multisets.

## Capabilities

### Modified Capabilities
- `processor/pipeline-runtime` ("Result ordering" and "Early completion results and resources"
  replaced; delta in `specs/`)
- `processor/order-by` ("Tie contract"; delta in `specs/`)

## Impact

Tests and goldens across `main`, `processor` and `python`; no engine behaviour changes by itself.
