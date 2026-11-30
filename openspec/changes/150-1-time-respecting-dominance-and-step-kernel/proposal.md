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

- For each part: a decision record with the measured gate against change 150's search, kept only
  when it wins.
- Dominance for `count(DISTINCT a)`, `RETURN DISTINCT` endpoints and `EXISTS`, behind a consumer
  analysis proven by differential tests.
- A per-bound-node lower-bound scan of the temporal adjacency.

## Impact

`planner`, `graph`, `storage`, `processor`, `codegen`.
