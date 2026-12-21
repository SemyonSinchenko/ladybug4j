# Proposal

Draft stub from change 056 (2026-12-20); the maintainer places it in the order table.

Depends on: 056-adapt-execution-to-observed-work (candidate C15, design D1).

## Why

LDBC-shaped ic13 (shortest path between two persons) takes 6.32 ms against native's 3.52 ms at SF1 and 8 workers
(056 matrix, AWS host A, 4 rounds). Its recursive extend (056 attribution: AWS host R, r7i.4xlarge, Temurin 25.0.4.1, the 054 tree, interpreted, 8 workers, 5 s warm-up then one profiled run per query, idle states not controlled, one session; indicative) runs 5 levels, visits 9,163 of
the 9,892 persons and scans 361,246 edges in 6.97 ms. A level whose frontier covers most unvisited nodes scans fewer
edges bottom-up (each unvisited node checks its neighbours for a frontier member and stops at the first) than
top-down; direction-optimizing BFS switches per level from the frontier's and the unvisited set's edge counts.

## What Changes

- Candidate: per level, choose top-down or bottom-up from exact counts (frontier edges against unvisited edges),
  for unweighted shortest-path and reachability steps over one relationship table with both CSR directions.
- Bound first: edges scanned per level of ic13 and the recursive LDBC queries, top-down against bottom-up.
- Gate: ic13 and the recursive queries of the LDBC regression set at 1 and 8 workers against native and the same
  tree, noise cell, four forks.

## Impact

`processor` / `graph` recursive step kernels (the coordinator-run level loop).
