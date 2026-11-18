# Proposal

Depends on: 135-1-batch-extend-over-bound-nodes (the decoded row window the kernels run on);
126-fuse-filters-into-scans; 129-cut-per-bound-node-extend-cost (the extend model). Formerly change
148; the maintainer moved it here, next to the extend fixes, on 2026-11-17, for temporal paths and
complex edge-property predicates such as the anti-money-laundering case.

## Why

On temporal and transaction graphs, the predicates that matter are on edges: a time
window on `t.ts`, an amount threshold, or a relation between the edge and the bound node
(`t.ts - a.createdAt`). Today `Distinct boundary kinds` makes every CSR extend end a
generated block. The extend emits every neighbor and its relationship properties, and
only then does a filter region reject most of them.

The neighbors are the factorized side of the plan. Filtering them after emission costs
decode work, selection writes and the downstream per-neighbor processing of rows that
are discarded. It also prevents neighbor aggregates (count, sum, min, max of a
relationship property per bound node) from being computed without flattening.

The fourth checkpoint (change 135) measured the cost: a predicate pushed over an extend
runs on each bound node's two-row neighbour batch and takes about 26 % of a filtered
typed `extend` (E3 of change 135.1's analysis); native evaluates it once over a decoded
block of many bound nodes.

Code generation fits here precisely because the operator boundary is a contract
boundary, not a data boundary. The extend can call a borrowed kernel on its own neighbor
batch while the operator stays visible.

## What Changes

- **Extend-step kernels:** an extend may carry one borrowed kernel, which runs on each
  neighbor batch before the batch is published:
  - **predicate kernels:** conjunctions over relationship properties, neighbor IDs and
    broadcast values of the bound side (flat columns of earlier chunks). They refine
    the neighbor selection in place.
    A predicate kernel runs once per decoded row window of change 135.1, not per bound
    node, in the interpreted backend as well as the generated one. It evaluates only the
    rows the window serves, so errors and their order match the unfused plan.
  - **aggregate kernels:** when the optimizer proves that the only consumer is an
    aggregate over the neighbors of each bound node (`count`, `sum`, `min`, `max` of a
    relationship property, with an optional predicate), the extend emits one aggregate
    row per bound node. It does not emit the neighbors. Factorization and multiplicity
    rules are preserved, and the rewrite is shown in `EXPLAIN`.
- **Planning:** the optimizer moves an eligible filter or aggregate into the extend only
  when the semantics are identical. Its eligibility rules are listed in `design.md` and
  pinned by plan golden tests. A predicate that references the other side of a later
  join is not eligible.
- **Backends:** the kernel comes from the change 105 emitter, so it exists as a
  build-time kernel (interpreted) and as a fused stage (generated). It follows the
  modes of change 107. The kernel ABI is the borrowing stage ABI, extended with the
  neighbor batch and the bound-side broadcast values.
- **Visibility:**
  - the extend stays a physical operator in `EXPLAIN` and in profiles, with its
    pushed-down kernel listed;
  - row counts before and after the kernel are both reported, so profiles stay
    comparable with the unfused plan;
  - generated-block, physical-operator and pipeline boundaries remain distinct.
- **Tests:**
  - differential tests against the unfused plan (extend, then filter or aggregate)
    over seeded graphs with hubs, empty adjacency lists, multi-batch continuation
    (`CSR expansion continuation`), both directions, multiple relationship tables,
    nulls in relationship properties and errors in predicates;
  - allocation budgets for steady-state neighbor batches;
  - native compatibility on the change 103 class A and B queries.
- **Measurement:** class A and class B queries that run, the change 47 controls, the
  fan-out ladder's filtered cells and the typed `extend` shape, through the change 102
  runner, in every mode, against native in the same session, recorded in `design.md`.
  The change is kept only with a measured win.

## Non-goals

Kernels inside recursive extend (change 150); fusion across a hash join; new
aggregate functions; window-bounded decode over a time-ordered adjacency (change 149,
which adds it to these kernels).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `storage/native-node-scan`: scan predicates over an extend become the extend's owned predicates
  (the filters that applied them are not mapped, no sampling decline).
- `storage/native-csr-scan`: decoded fixed-width predicate values are compacted to the survivors
  instead of decoded again.

The capabilities first listed here (`processor/pipeline-runtime`, `optimizer/graph-aware`,
`codegen/query-specific-simd`) are not modified: design D3 and D5 record why (the generated kernel
lost its gate; aggregates and relation predicates are D4 questions).

## Impact

`optimizer`, `processor`, `storage`, `codegen`.
