# Proposal

Depends on: 150-add-time-respecting-paths.

## Why

After changes 108–111 and 146–150, every class of the change 103 temporal workload runs in
Ladybug4j:
- window and arithmetic predicates;
- multi-edge predicates;
- time-respecting paths.

Each class has generated and interpreted variants, edge-step kernels and an optional
time-ordered adjacency. This is the gate for the second half of the thesis: faster than
native Ladybug on temporal graphs. It decides whether that claim is made, for which
query classes, and which mechanism earns it.

## What Changes

- **Run** through the change 102 runner, on every scale the change 103 generator
  provides locally, single worker and four workers, cold and warm:
  - the full change 103 workload;
  - the change 47 regression queries as control.
- **Ablation** per query class, each mechanism switched on alone and together:
  - interpreted vs generated (`INTERPRETED`, `ADAPTIVE`);
  - extend-step kernels off and on (change 135.2);
  - temporal adjacency off and on (change 149);
  - path-predicate rewrite off and on (change 150).

  The gain is thereby attributed to code generation, to the data structure or to the
  algorithm. Code generation must not get credit for an algorithmic win.
- **Report** in `design.md`:
  - per query, Ladybug4j against native with the exact scope;
  - per mechanism, its share of the gain;
  - cold-run costs.
- **Outcome**, accepted by the maintainer and written into the thesis section of
  `openspec/README.md`:
  - which query classes Ladybug4j claims to be faster on, under which conditions;
  - which mechanisms are kept;
  - which are narrowed or removed by follow-up changes.
- The maintainer runs the larger scales and AWS machines with the same commands. Their
  results replace the local ones in the outcome when available.

## Non-goals

New features; fixing defects found by the run, which become new changes.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
None. The outcome is recorded in `design.md` and in the roadmap thesis text.

## Impact

None on code. `openspec/README.md` thesis section.
