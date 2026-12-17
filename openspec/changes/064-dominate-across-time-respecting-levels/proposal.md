# Proposal

Draft stub from change 039 (2026-12-17), carrying the third lever of legacy 150.1 that 039 did not take; the
maintainer places it in the order table.

Depends on: 039-speed-up-time-respecting-step.

## Why

Dominance pruning (legacy 150.1) drops an entry dominated by another entry of the same level, source and node. An
entry reaching a node at a later level in a state no better than an earlier level's entry for the same source and
node extends only to walks the earlier entry already extends to, one level later. Which result forms may drop it
is the first question: distinct-source extends stop at the first emission, distinct-endpoint extends emit one row
per passing entry and level, so a later-level row may still count. Legacy 150.1 named this lever; it was never
measured. 039 found no time in the dominance sweep itself (below 0.1 % of `c02`), so the gain would come
only from smaller later levels.

## What Changes

- A bounded per-batch record of the best states per (source, node) seen at earlier levels, consulted before an
  entry enters the next level, for marked extends only; equality with enumerate-then-filter on seeded graphs, and a
  gate on temporal `medium` and `large` (including the high-degree regime that the 150.1 medium-only gate could not
  show).

## Impact

`graph` time-respecting search.
