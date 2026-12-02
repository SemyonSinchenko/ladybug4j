# Proposal

Depends on: 150-add-time-respecting-paths, 149-add-rebuilt-temporal-adjacency.
Status: draft for discussion (added by the agent from change 150's design D7).

## Why

Change 150 rewrites the time-respecting class C forms into a state-carrying walk search with
multiplicity merging. It deferred four parts of its proposal (design D7), each with its reason:

- **Dominance pruning** for existence and distinct-endpoint forms. With a total window, the state
  is (first, last), and (n, f', l') dominates (n, f, l) when f' >= f and l' <= l. Using it needs a
  proof that the consumer reads neither multiplicities nor lengths.
- **Ordered adjacency.** A step reads only the edges after the entry's last value, by binary search
  in change 149's time-ordered lists. The adjacency scan takes one fixed window per scan today, not
  a lower bound per bound node.
- **Generated step kernel.** The pairwise test and the per-element relationship predicate fused
  into one kernel. AGENTS requires its own requirement, test and gate.
- **Multi-source search.** Change 150's gate found the all-source forms at a near-constant
  10.5–11 s for lengths 2–4, about the length-2 control's time. The per-source walk over every
  account dominates, so sources batched per level should cut it.
- **Wider forms:** parameter bounds (`$gap`, `$window`), `DATE` and `INT32` properties, and the
  `range(2, length(p))` index form.

## What Changes

- **Multi-source search.** A time-respecting extend searches its sources in batches: one level
  holds the entries of every source of the batch, keyed by source. Rows keep change 150's order
  (source, level, entry).
- **Result forms.** A consumer analysis marks a time-respecting extend whose consumers read neither
  multiplicities nor lengths: distinct sources (`count(DISTINCT a)`) or distinct endpoints
  (`RETURN DISTINCT a.id, b.id`). Such an extend emits one row per passing entry instead of one
  per walk, stops a source at its first passing entry when only sources are read, and prunes
  dominated states.
- **Ordered steps.** Where the condition has a pairwise conjunct and the temporal adjacency is
  available, a step reads from each bound node only the edges whose value can pass for at least
  one of that node's entries. The bounds come from a per-node range search in change 149's
  adjacency.
- **Generated step kernel, decided by a gate.** The step is attributed first. A generated kernel
  that fuses the relationship predicate and the pairwise test is built only if the attribution
  leaves it room to win, and kept only if it wins its gate. Otherwise the decision record says why
  it was not built.
- **Wider forms:** parameter bounds, `DATE` and `INT32` properties, and the `range(2, length(p))`
  index form, each under change 150's error-free rule.
- One AWS gate per mechanism against change 150's search in the same session, plus native for the
  class C queries. A mechanism that loses its gate is removed.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `graph/time-respecting-expansion`: wider recognized forms and error-free cases; batched sources;
  distinct result forms with dominance; ordered steps; the step-kernel gate.
- `optimizer/graph-aware`: the consumer analysis that marks a time-respecting extend's result
  form.
- `processor/pipeline-runtime`: a time-respecting extend's sources run in batches, and a marked
  extend emits one row per passing entry.
- `storage/rebuilt-temporal-adjacency`: a recursive scan that reads each bound node's edges inside
  its own range.

## Impact

- Code: `planner` (wider recognition), `optimizer` (consumer analysis), `graph`
  (`TimeRespectingSearch`: source batches, dominance, ordered steps), `storage` (per-node ranges
  in the relationship scan), `processor` (`RecursiveExtend` emission), `codegen` (only if the step
  kernel is built), `benchmark` (gate script).
- `support-matrix.json`: no status changes. The `supportedScope` texts of `TimeRespectingSearch`
  and `TimeRespectingCondition` gain the wider forms and the distinct result forms. A kept
  generated step kernel adds one `codegen` entry.
- Native compatibility: query results stay exactly those of enumerate-then-filter; no storage
  format changes.
