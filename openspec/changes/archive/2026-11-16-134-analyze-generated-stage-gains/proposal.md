# Proposal

Depends on: 132-analyze-memory-checks-and-jit-in-hot-paths (the compiled-code method it reuses);
124-15-run-third-performance-checkpoint (the evidence); 125-harden-checkpoint-kit (equal
measuring windows).

## Why

Code generation is the project's research thesis, and in change 124.15 the generated (eager)
path fell behind the interpreted one:

- Eager at 4 workers, LDBC SF0.1, HEAD / 124.10: **1.044** (best of two forks), where interpreted
  improved to 0.844 (tree ladder).
- Eager / interpreted at 1 worker: typed `small` 0.93 -> 0.97, `medium` 0.82 -> 0.88, `large`
  0.83 -> 0.87 (124.10 -> 124.15); the eager gap to native fell 2-12 % where interpreted fell
  13-23 %.
- Changes 124.11-124.13 targeted the interpreter's kernel loops (bitmap padding, word loads),
  batch reuse in extend, and the scheduler. Whether the fused stages use the same padded word
  loops and reset paths is not known.
- Adaptive mode, first measured: on typed `medium` core at 1 worker, adaptive at batch thresholds
  1 k and 10 k ran 0.82 and 0.79 of interpreted and 0.93 and 0.89 of eager. Its cells used the
  LDBC windows and the baselines the shorter typed ones, so this is a lead.

## What Changes

- **Attribution of the eager-interpreted difference** per typed core shape and LDBC query: the
  generated stage's compiled loops against the interpreter's (the method of change 132),
  bitmap padding and word loads in generated code, per-batch reset and view reuse in generated
  regions, and compile and class-loading cost inside the measured window.
- **Fixes the attribution justifies**, through the kernel emitter only (one definition per
  operation).
- **Adaptive mode re-measured with equal windows** against interpreted and eager on typed
  `small` / `medium` core and LDBC SF0.1 and SF1, 1 and 4 workers; a decision on the default
  codegen mode recorded in design.md (the current default stays unless the measurement wins).
- **Gate (at most one hour)** with the cells above.

## Non-goals

- New generated operators (changes 152, 154, 135); Vector API kernels (change 148's rules).

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `codegen/kernel-emitter`: generated stages share the interpreter's loop shape facts.

## Impact

- `codegen` (emitter, region stages), `expression` (shared loop helpers), the kit's gate profile.
