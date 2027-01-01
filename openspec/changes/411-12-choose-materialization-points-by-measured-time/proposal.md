# Proposal: Choose materialization points by measured time

Status: draft stub, kept by the maintainer (2026-12-29) as worth checking. Codegen block, part 12 (added 2026-12-29, after the maintainer's review of
[SML]). Needs parts 2, 5 and 7. Audit first; not implemented.

Source: [SML] Boehm, Reinwald, Hutchison, Sen, Evfimievski, Pansare, "On Optimizing Operator Fusion
Plans for Large-Scale Machine Learning in SystemML", PVLDB 11(12), 2018.

## What the paper does

- **Partial fusion plans in a memo table (§3).** One bottom-up pass over the operator DAG
  (open-fuse-merge-close, linear in the operators) records, per operator, every valid way it can open,
  extend or merge a fused operator of each template type. Fusion decisions are local; plans are not
  combined at this stage.
- **Interesting points (§4.1).** The search space per independent partition is the set of
  *materialization points* (outputs with several consumers: keep the value or recompute it in each
  consumer) and *template switches* (edges where the input admits a template the consumer does not,
  needed to find sparsity-exploiting plans). Each point is a boolean; a partition has `2^|M|` plans.
- **Cost model (§4.2).** Per fused operator, write time plus `max(read, compute)` time, from sizes
  normalized by peak memory bandwidth and peak FLOP rate, scaled by sparsity for sparsity-exploiting
  operators. Only used to compare plans.
- **Enumeration (§4.3).** Linearized search with cost-based skip-ahead and structural pruning by cut
  sets, started with the fuse-all and fuse-no-redundancy plans as upper bounds; anytime.
- **Results (§5.4-5.5).** The exact choice beats the better of fuse-all and fuse-no-redundancy by up
  to 27 % on single-node algorithms with complex DAGs (L2SVM, MLogreg, GLM). On distributed runs
  fuse-all lost to the unfused plan on L2SVM and MLogreg. Both heuristics are brittle; neither wins
  everywhere.

## What Ladybug4j has

`Partition` fixes the run boundaries by rule: a new run at a row-domain change, at a flat node that
must follow a refinement, or at `MAX_NODES_PER_RUN`. A value read by a later run is materialized in
stage-owned scratch; calls are merged only within one step, never across a filter. So every shared
value is materialized (fuse-no-redundancy within a region), and the region is one fused unit as far
as the rules allow (fuse-all otherwise). Part 2 makes the loop form a criterion and keeps a
cost-based fusion planner as a non-goal, with these two plans as its bounds.

## What Changes (candidate)

- Enumerate, per region, the interesting points only: values with readers in more than one run
  (materialize or recompute in each reader) and run boundaries where the loop form changes
  (part 2's classes). Cap the variants per region (for example four), keeping the planned partition.
- No analytic cost model: the variants become alternatives on part 7's measured per-morsel
  selector, as part 9 does for orders. Each variant is its own stage key (part 5); only explored
  variants are compiled.
- This is compatible with part 2's non-goal: the choice is measured, not cost-based. If the audit
  shows that one static rule matches the measured winner everywhere, the part closes with that rule
  folded into part 2.

## Audit first

Count, across the LDBC, LSQB, FinBench, SNB, scenario, types and temporal corpora, the regions with
a value read by several runs or with a form-changing boundary, and their share of the query time.
For the largest, time the forced variants (materialize, recompute, split, merge). Close the part if
no variant beats the planned partition by more than noise.

## Gate

Geomean at most 0.98 on the queries with adapted regions, no query above 1.03, identical results and
error outcomes, at 1 and 8 workers, with a HEAD-vs-HEAD noise cell.

## Capabilities

### Modified Capabilities
- `codegen/fused-stages` (run partition)

## Impact

`codegen` (`Partition`, `StageCompiler`, stage key), part 7's selector.

## Input from 411-2 (2027-01-01)

411-2 splits a stage method over 5,000 bytes by halving the nodes per run, materializing each value that
crosses a run boundary in a scratch vector. Its gate (AWS c7i host C, 1 worker, warm, a filter over one sum of
k fallible terms on types-small) shows the cost of those materialization points: a split to 2,500 bytes costs
1.50x on an 8-term region that fits one 4,235-byte method, and from 24 terms the interpreter beats every split
form (81.0 ms against 137.0 at 5,000 bytes and 94.7 at 2,500, 24 terms); yet the 2,500-byte split wins
0.90 on LDBC-shaped `b3-bool-work` (a 3,930-byte boolean filter run). Where to split a long run is a
materialization choice this part could make by measured time.
