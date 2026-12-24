# Proposal

Draft stub from change 085 (2026-12-23); the maintainer places it in the order table.

Depends on: 085-choose-the-bfs-direction-per-level.

## Why

A single-shortest-path search between bound endpoints runs its whole breadth-first search: the output-node mask
(the destination side) is applied only when paths are enumerated (`RecursiveExtend.enumerate` runs
`FrontierRuntime.run` to its last level, then filters destinations with `allows`). LDBC-shaped ic13's pair is at
distance 2 at SF1, yet the search runs 5 levels, reaches 9,163 persons and reads 361,246 list entries; stopping after
the level that reaches the destination would read 21,518 (levels 1 and 2), a bidirectional search 335 (085 design
D1: exact counts from the SF1 `person_knows_person` CSV, AWS host C, 2026-12-23). Native's BFS ends once every
target node is reached. 085's bottom-up levels cut the same search to about 57,900 entries; the two combine.

## What Changes

- Candidate: when a first-visit search has an output-node mask with few masked nodes (a destination bound by a
  primary key), count the masked nodes the search reaches and end the run after the level that reaches the last one;
  the paths of later levels are longer than a shortest path to every destination and are never reported. A lower
  bound above the reaching level, `ALL SHORTEST` and path-length consumers keep the same results.
- Second candidate, measured against the first: a bidirectional search for a single source and a single destination.
- Gate: LDBC-shaped SF1 ic13 at 1 and 8 workers against native and the tree without it, noise cell, four forks.

## Impact

`graph` (`FrontierRuntime` stop condition), `processor` (`RecursiveExtend` passes the output mask's count).
