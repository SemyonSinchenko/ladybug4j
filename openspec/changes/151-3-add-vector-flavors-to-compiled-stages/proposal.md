# Proposal

Depends on: 151-1-switch-stages-to-classfile-backend (the flavors are emitted by the backend that
discussion keeps; if change 151.1 is dropped, they are emitted by the Janino backend and this dependency
falls away); 151-2-tier-regions-by-measured-time (flavors live only in post-trigger stages);
147-select-kernel-flavors-per-batch (per-batch flavor choice); 135-22-spike-compile-cost-and-tiering
(archived: the flavor prototype and JMH grid); 135-25-decide-night-spike-findings (design D6). Added by
the maintainer on 2026-11-23 from change 135.25.

## Why

Change 135.22 D2 measured Vector API flavors inside compiled stages: on its JMH grid (9 shapes x nulls
0/10 % x `ALL`/`BITMASK-50`) stages with vector flavors ran at 0.651 of the interpreter against 0.868
for scalar-generated stages; compare-to-bitmask on whole 64-row words 0.66, nullable `INT64` `+` 0.44.
The generated scalar `DOUBLE` `+` is slower than the interpreter (1.55); its vector flavor is at par
(1.02). End to end, vector / eager was typed medium 0.957 and typed large 0.919. Today's main spec
forbids Vector API types in fused stages ("Plain Java generated stages").

## What Changes

- **Compare-to-bitmask flavor:** compiled stages compare a fixed-width column with a flat constant or a
  second column a 64-row word at a time with Vector API masks, ORed into the result word and ANDed once
  with selection and validity words.
- **Nullable `INT64` `+` flavor:** vector add with overflow detection per word; an overflowing word
  re-runs on the scalar path, so values, validity and first-error order equal the scalar stage.
- **`DOUBLE` `+`:** the generated scalar loop is not used; the region uses the vector flavor or stays on
  the build-time kernel, by the decision record.
- **Post-trigger only:** flavors appear only in stages compiled after the trigger (change 151.2) or in
  eager mode; build-time kernels stay plain Java.
- **Per batch from exact facts:** a flavor is chosen once per batch from exact batch facts (change 147),
  never per row.
- **Decision records:** one record per flavor in `docs/not-for-humans/kernel-decisions.md` with the
  record format's grid, machine and JMH configuration; a flavor whose record loses is removed.
- **Tests:** differential tests of every flavor against the scalar stage and the row reference: nulls,
  tails, sliced and misaligned buffers, `ALL`/`INDEXED`/`BITMASK` selections, overflow at kept and
  dropped rows; forced-flavor test mode; allocation budgets.
- **Measurement (AWS):** typed medium and large, temporal medium, LDBC SF1, vector against scalar
  compiled stages in one session.

## Gate

Each flavor is kept only with its decision record's win on the gate machine and no end-to-end
regression beyond the noise rule.

## Non-goals

- Vector flavors in build-time interpreter kernels.
- Operations beyond compare and `INT64`/`DOUBLE` `+`; further flavors need their own records.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `codegen/kernel-emitter`: "Plain Java generated stages" (Vector API flavors allowed in compiled
  stages with a decision record).
- `codegen/query-specific-simd`: "Semantic equivalence with scalar", "Evaluation order and first error"
  (overflow re-run), "Differential coverage".

## Impact

`codegen`, `function` (flavor helpers), `docs/not-for-humans/kernel-decisions.md`, the remote kit.
