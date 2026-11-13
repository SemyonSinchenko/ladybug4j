# Proposal

Depends on: 131-evaluate-dictionary-predicates.

## Scope after change 124.9 (maintainer decision 2026-11-13)

Change 124.9 delivers the per-batch dispatch on exact structural facts (operand flatness,
may-have-nulls, selection form), its forced-combination differential tests, and the generated
dense and per-row loops. This change keeps only the choice between flavors by measured crossover
thresholds on exact non-structural facts (selection density, null count, ASCII fact, lengths). Such
a choice is what the K7 outcome still rejects unless a change 129 decision record shows a
crossover the static choice loses; the maintainer drops this change when change 129 reports no
multi-flavor kernel.

## Why

Change 129 produces crossover tables for kernels where different flavors win on
different data. Exact per-batch facts (selection density, null count, ASCII fact,
lengths) are available at almost no cost. A per-batch choice based on them is
deterministic and testable. Prior art is Vectorwise's micro adaptivity
(SIGMOD 2013).

## What Changes

- For each multi-flavor kernel, generate a per-batch selector from the change 129
  thresholds. The selector is one branch per batch, never per row.
- At most two flavors per call site, so the site stays bimorphic and inlinable.
  Generated stages count the extra flavor against their bytecode budget.
- A test mode forces each flavor. Differential tests run every flavor against the
  scalar oracle.
- Profiles report rows per flavor.
- Runtime learning (timed exploration per operator and worker) is **not** included;
  it may be proposed later only if a measurement shows the static thresholds are
  wrong.

## Non-goals

Runtime learning.

## Capabilities

### New Capabilities
- `codegen/flavor-selection`: per-batch flavor choice, forced-flavor test mode.

### Modified Capabilities
None.

## Impact

`codegen`, `function`, `expression`.
