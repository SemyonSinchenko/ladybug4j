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

## Non-goals

- A per-batch string path in generated stages.
- New string kernels.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `function/byte-strings`: SIMD enablement policy and kernel accounting (wired or removed).

## Impact

`function` (string kernels), `expression` (interpreted string predicates, if wired),
`docs/not-for-humans/kernel-decisions.md`.
