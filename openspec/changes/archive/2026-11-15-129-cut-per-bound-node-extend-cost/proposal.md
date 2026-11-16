# Proposal

Depends on: 128-count-workers-from-source-work (the fan-out ladder at 4 and 7 workers is
measured with the fixed worker rule); 124-12-batch-extend-per-bound-node-costs (its D4 analysis
and proposed follow-up); 124-15-run-third-performance-checkpoint (the evidence).

## Why

Graph extension is the largest gap to native in change 124.15 (instance B, stable host):

- typed `extend` shapes 8.0-10.0x native at `small`, `medium` and `large` alike, at 1 worker;
- the fan-out ladder 5.1x at 1 worker and 8.3x at 4 workers, 517-752 ns per bound node against
  native's 58-132 ns;
- change 124.12 cut 21-32 % per bound node and left this gap as the per-batch protocol of a
  one-row batch through every operator above the extend.

Native `v0.22.1` flattens the bound group below a one-direction extend too
(`LogicalExtend::computeFactorizedSchema`); the planner here mirrors that with an explicit
`FLATTEN` (124.12 D4). So native's advantage is not a different batch shape: each one-row batch
costs it little in every operator above the extend, where each costs Ladybug4j far more.

## What Changes

- **Attribution:** for the fan-out ladder's degree-1 and degree-1024 buckets and the typed
  `extend` shapes, the cost per bound node in each operator above the extend (expression
  evaluation, filter, projection, hash-join probe, aggregate, limit, result collection), with
  JFR and focused JMH; the table goes into design.md next to native's per-operator times from
  `PROFILE`.
- **Decision between two models,** recorded in design.md:
  - **A, native model, cheaper per batch:** keep the flat bound group and cut what a one-row batch
    pays per operator (per-batch setup, selection and multiplicity handling, view refresh,
    profile counters), as the attribution names it;
  - **B, dependent factorization groups:** keep the bound group unflat below extends whose
    consumers allow it, and give the generic operators a dependent-group path that maps child
    rows to parent rows through the packed descriptor (124.12's proposed follow-up), beyond
    native's model and through every generic operator.
  Prefer A unless the attribution shows it cannot reach the accept rule.
- **Implementation of the chosen model**, with unit tests over in-memory tables, plan goldens,
  results equal to native's on the LDBC, typed and fan-out sets, and the allocation budgets of
  124.12 kept.
- **Gate (at most one hour):** the fan-out ladder at 1 and 4 workers, typed `extend` shapes,
  LDBC SF0.1 and SF1, HEAD against the previous tree, two forks per one-worker cell.

## Non-goals

- Generated extend kernels (change 152); recursive extension.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `processor/pipeline-runtime`: the per-bound-node cost of extend is bounded.

## Impact

- `processor` (extend and the operators above it), `planner` if model B is chosen, plan goldens,
  the kit's gate profile.
