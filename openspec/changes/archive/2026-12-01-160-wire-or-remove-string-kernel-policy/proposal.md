# Proposal

Depends on: 151-3-add-vector-flavors-to-compiled-stages (its predecessor in the order). Added by the
maintainer on 2026-11-25 when change 147 was dropped (option B of its escalation).

## Why

`StringKernelPolicy` and `StringMorselKernels` choose per morsel between the scalar byte loops and the
ASCII Vector API `EQUALS`/`CONTAINS` kernels from exact batch facts and a measured matrix (stage 08;
re-measured by change 135.12, `docs/not-for-humans/kernel-decisions.md`: vector faster by a median of
11-77 % in every bucket except `CONTAINS` under 16 bytes). No query path calls them: interpreted and
generated string predicates both run the scalar `StringKernels` through the per-value definitions. A
measured kernel that nothing runs is the "kept just in case" code that the project rules remove.

## What Changes

One of the two, decided in this change's design from a bounded measurement:

- **Wire:** interpreted (build-time kernel) string `EQUALS`, `<>` and `CONTAINS` predicates over ASCII
  operands choose their path per morsel through the policy, with the policy's metrics reported in query
  profiles. Generated stages keep the scalar definitions (`codegen/query-specific-simd`: generated stages
  select no string path per batch).
- **Remove:** the policy, the morsel kernels, the ASCII vector kernels, their metrics and tests, and the
  decision record's entry; the `function/byte-strings` requirements on the SIMD enablement policy and
  kernel accounting are removed by a spec delta.

The choice weighs the end-to-end share of string predicates (0-1.9 % of the LDBC queries, change 132)
and a typed string-filter smoke measurement against the maintenance and inlining cost.

**Decided: Remove** (design D1). Wiring cannot take the vector path on any query: no execution vector
carries an `ASCII` encoding fact, and the policy dispatches every unconfirmed operand scalar. A
producer fact would be a new change, and no measurement inside this change's scope can alter the
outcome, so the smoke measurement is not run. The encoding facts, whose only consumer is the removed
ASCII path, go with it (design D3).

## Non-goals

- A per-batch string path in generated stages.
- New string kernels.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `function/byte-strings`: the SIMD enablement policy, the vector ASCII kernels, encoding facts and
  path-dispatch requirements are removed; kernel accounting, byte views, constants, non-ASCII
  routing and selection integration lose their vector-path and encoding-fact clauses.
- `codegen/query-specific-simd`: "String predicates use the byte-string kernels" no longer mentions
  per-batch string path selection, which no backend has any longer.
- `binder/query-binding`: "Immutable typed constants" no longer requires an encoding fact on string
  constants.

## Impact

`function` (string kernels, the vector ID hash's machine facts), `binder` and `main` tests that read
encoding facts, `codegen` and `main` architecture test lists, the change 135.10 benchmark kit
(`StringKernelBenchmark` phase), `support-matrix.json`, `build-manifest.json`,
`docs/not-for-humans/kernel-decisions.md`.
