# Proposal

Draft stub from change 077 (2026-12-22); the maintainer places it in the order table.

Depends on: 077-evaluate-filters-over-probe-output-inside-the-probe (design D1); the `COUNT_EXTEND_CHAIN` rewrite (legacy 124.6).

## Why

LSQB SF1 q5 counts tag-message-reply-tag chains whose end tags differ. With the filter
`id(tag1) <> id(tag2)` it runs a hash join that emits 2.9 million batches of about 5 rows and takes about 3.8 s at 1
worker (AWS c7i, warm). Without the filter the same chain is counted by `COUNT_EXTEND_CHAIN` in about 0.22 s. The
query with `id(tag1) = id(tag2)` runs the same slow plan, so the rows are built only because of an inequality
between the chain's end nodes.

## What Changes

- Candidate: count a chain whose only filter is `id(a) <> id(b)` (or `a <> b`) between its two end nodes as the
  chain count minus the count of chains whose ends are the same node. The equal-ends count is a per-middle-edge
  intersection of two sorted adjacency lists: for q5, for each reply edge, the tags its message and its comment
  share.
- An upper bound first: the equal-ends count of q5 by a hand-written intersection loop over the reply edges, against
  `COUNT_EXTEND_CHAIN` and native.
- Gate: LSQB SF1 at 1 and 8 workers, native, the tree without it, noise cell, four forks; results must equal the
  row plan's count.

## Impact

optimizer (count rewrite for an end-inequality filter), processor (`COUNT_EXTEND_CHAIN` with an equal-ends
intersection term).
