# Proposal: Choose paths per morsel by measured time

Status: draft stub. Codegen block, part 7 of 11 (the former draft 411, item 1, and the "by planned
form" memory of its item 4). Needs parts 5 and 6. One selector, one profile format; parts 8 and 9
add variants to it, and change 430 (observed-cardinality re-planning) shares its vocabulary
("adaptive execution") and profile format.

## Why

Adaptive mode switches once, only from interpreted to generated, and never checks that the generated
stage is faster. Measured on Ladybug4j it is not always: eager on scan and filter cells ran at
1.15-1.75 of interpreted; types-medium filters at up to 1.17-1.18 (10 % DOUBLE, TIMESTAMP,
DECIMAL(18)); temporal B at 1.23 at 1 worker with a late tier-up; expression shapes at 0.34-0.84
(decisions 134 and 135 D5; `measurements.md`). The generated extend predicate kernel wins on windows
and loses on low-degree fan-out (part 8). A stage's flavour (scalar or Vector API) is a second choice
with the same shape.

## What Changes

1. **Selector.** Per region and operator stage, a decaying average of nanoseconds per input row per
   variant. Variants here: interpreted, generated, and per kernel the scalar or vector flavour.
   - Measured with the existing clock pair per batch or morsel, in worker-local primitives, never per
     row; deltas added to the shared averages at a morsel boundary (the JIT state is a process fact,
     and a worker with few morsels would never measure both paths alone).
   - Dense and sparse batches averaged apart (an exact batch fact: selection form and count).
   - Only warm variants (part 6) feed the averages; stateless regions take their numbers from shadow
     batches, stateful stages from foreground exploration.
   - Exploration bounded by time: the variant currently slower gets at most a fixed fraction of the
     region's measured time (candidate 2 %), which bounds the loss by the same fraction; a worker takes
     an exploration morsel only when the time already measured pays for its predicted cost.
   - Switches in either direction only at a morsel boundary; a single-morsel pipeline stays on one
     variant; a minimum relative gain (hysteresis) so two equal variants do not alternate.
   - Averages age, so a changed selectivity or a deoptimized stage is measured again.
2. **Shared state.** Expression regions keep one worker state per path for the execution, each
   releasing its buffers once. Hash, aggregate and top-k stages switch between paths over one shared
   operator state (the hash or aggregate table), never two, so a mid-run switch never splits groups.
3. **Memory by planned form.** Each variant's averages are kept per planned form, so the next
   execution starts on the last winner; they are not shared by key, since one key serves different
   tables, selectivities and selection forms. A new planned form whose key is warm starts generated,
   as a cache hit does today, and measures from there.
4. **Profile.** Per-variant averages, exploration time, switch counts and the reason of each switch;
   the same "plan versions" style as change 429's profile.
5. **Pinning for tests.** Internal execution options pin a variant; tests that need one path use them.

## Mechanism tests (deterministic clock)

- A stage whose generated path a test hook makes slower ends on the interpreter, and the time on the
  slower path stays within the exploration bound plus one morsel.
- Switching both ways within one execution keeps the interpreted rows, errors, error order and buffer
  releases; an aggregate switched mid-run gives the same groups.
- Equal variants do not alternate.

## Gate

AWS, the maintainer's runs, against part 6 (one-way): geomean at most 1.0 overall, at most 1.0 against
eager on the expression, types and temporal shapes where eager wins, no cell above 1.05; SF0.1 and
SF1, 1 and 8 workers, warm and cold, HEAD-vs-HEAD noise cell, at least four forks.

## Capabilities

### Modified Capabilities
- `codegen/fused-stages` ("One stable stage binding per execution", "Morsel-boundary switch",
  "Code generation disclosure")
- `processor/pipeline-runtime` ("Execution profile": per-variant averages, exploration time, switches)

## Impact

`codegen`, `processor`; allocation-budget tests (per morsel only).
