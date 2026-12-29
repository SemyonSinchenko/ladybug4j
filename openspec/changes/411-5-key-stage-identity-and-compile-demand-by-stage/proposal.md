# Proposal: Key stage identity and compile demand by stage

Status: draft stub. Codegen block, part 5 of 11 (the former draft 411, items 4 and 5, first half).
Deterministic mechanism; no measured choice yet. Independent of draft 425 (plan-cache
normalization), which benefits from it and may land before or after.

## Why

- **Compile demand lives per prepared statement.** `AdaptiveRegion` accumulates interpreted time per
  prepared statement, and the plan cache is keyed by exact query text. So `x > 10`, `x > 11` and
  `x > 12` are three plans sharing one stage key, and each must reach the 200 ms budget alone. A
  workload that writes its literals into the text may never compile.
- **Parameter indexes are in the stage key.** `StageIR.render()` writes `p<n>` for a parameter node
  and distinguishes `PARAMETER` from `LITERAL`. So `x > 10`, `x > $a` as parameter 0 and `x > $b` as
  parameter 1 compile three classes with the same code, because generated code reads a parameter
  slot exactly like a literal slot. Draft 425's literal lifting would turn literals into hidden
  parameters at varying indexes and keep missing the stage cache without this change.

## What Changes

1. **Parameters leave the key form.** Render parameter and literal nodes both as a constant slot,
   keeping the slot's type and nullability in the key. The slot's parameter index is read from the
   region's own IR (`GeneratedRegionStage.slotValues`), not from the cached class. In the IR a
   parameter node is still never merged with a literal or another parameter. Before the change, check
   that the operator-stage and fused-argument texts hold no other parameter identity. This revises the
   key form of decision 120 and the main spec "Canonical cache key".
2. **Per-key records, per database.** A bounded map from stage cache key to: accumulated interpreted
   time (the compile demand), compile state, and (from part 6) warm state. The record exists before
   any compilation and outlives the class's eviction from `StageCache`, so it lives in its own bounded
   map. The demand survives an eviction; the warm state belongs to one class, so an eviction resets it.
3. The adaptive trigger reads the per-key demand instead of the per-statement one; its budget and
   fallbacks are unchanged.

## Mechanism tests (deterministic clock)

- One hundred texts that differ only in a literal, each below the budget but together above it,
  request exactly one compilation. Today they request none.
- The same filter written with a literal, with parameter 0 and with parameter 1 has one stage key
  and one class.
- An evicted class keeps its key's demand and loses its warm state.

## Capabilities

### Modified Capabilities
- `codegen/fused-stages` ("Canonical cache key", "Parameters are execution constants", "Adaptive
  compile trigger by measured time", "Bounded reclaimable cache")

## Impact

`codegen` (`StageIR`, `StageCacheKey`, `AdaptiveRegion`, a bounded per-key record map),
`processor` (where regions bind slots). Draft 339 lists inputs the stage key still lacks (semantic
settings, `maxSourceChars`, `VectorOps.VERSION`); these records inherit whatever the key misses.
