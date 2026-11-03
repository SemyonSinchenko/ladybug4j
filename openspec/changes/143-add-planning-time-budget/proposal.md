# Proposal

Depends on: 142-generate-hash-and-aggregate-stages.

## Why

On the change 47 SF0.1 profiles, the OPTIMIZE phase alone takes 2.6–38.1 ms per query
(q07 38.1 ms, q10 25.9 ms), while many of those queries execute in 4–30 ms. For an
embedded database, and for LDBC-style short reads, preparation is a first-class cost.
The first half of the thesis (the same performance class as native Ladybug on
join-heavy workloads) cannot be met with a planner slower than the queries it plans.

The rules in `AGENTS.md` for plan-time hot paths (cached hash codes, no repeated
structural comparison of large record trees) have not been audited against the
optimizer and the join-order enumeration since they were written.

## What Changes

- **Measure** prepare phases (parse, bind, plan, optimize, map, codegen) for the
  change 47 and change 103 queries:
  - against the native prepare time of the same queries, through the change 103
    runner's prepare-only mode;
  - with JFR allocation and CPU profiles of the optimizer.

  The baseline is recorded in `design.md`.
- **Fix** the measured hot spots, in the plan-time hot-path rules' terms. Candidates
  include:
  - structural `equals`/`hashCode` on plan and expression trees during enumeration;
  - repeated subplan costing;
  - repeated cardinality estimation for the same subgraph;
  - allocation in the join-order dynamic program.
- **Budget:** a golden test per regression query pins an upper bound on optimizer work,
  counted as subplans enumerated and costed. It does not pin time. Growth is a visible
  spec delta.
- **Prepared-statement reuse:** `design.md` states which prepare phases a cached
  statement skips on re-execution. A test checks that re-execution does no planning.
- Plans stay identical: plan golden tests and the native compatibility suite are
  unchanged.

## Non-goals

New rewrite rules; cost-model changes that alter plans (a separate change if
measurements ask for it).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `optimizer/graph-aware`: the enumeration-work budget.
- `planner/optimizable-plan`: cached identities used by enumeration.

## Impact

`planner`, `optimizer`, `main` (prepare profiling).
