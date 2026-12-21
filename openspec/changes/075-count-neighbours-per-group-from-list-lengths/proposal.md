# Proposal

Draft stub from change 050 (2026-12-19); the maintainer places it in the order table.

Depends on: 050-batch-aggregate-and-distinct-input (candidate C5, design D3), 048-implement-count-rel-table
(`CountChainRuntime.degreeSum`).

## Why

A grouped neighbour count such as LDBC bi03 (`MATCH (p:Person)<-[:commentHasCreator]-(c:Comment) RETURN p.ID,
count(*) ... ORDER BY ... LIMIT 20`) expands every edge to count it: 2.05 million comments at SF1, so 11 ms at one
worker against native's 3.83 ms (2.88x) and 1.74x at 8 workers (AWS c7i host B, 2 forks, smoke). When the
neighbour is not used beyond the count, each group's count is the sum of its bound nodes' list lengths, which
`RelTableScan.degrees` reads without touching a row: 048's whole-table degree sum over 9,892 persons' knows lists
takes about 0.07 ms. 013-3's `COUNT_EXTEND_CHAIN` trees cover only the keyless count.

Evidence from 055: 055 attribution (2026-12-20; AWS host A, c7i.4xlarge, C1E/C6 off, 053 tree, interpreted, 1 worker,
warm, one profiled run per query, indicative), LDBC-shaped SF1: bi03 11.55 ms, of which the expanding pipeline 11.05
ms (2,052,169 edges, 11,334 batches: extend 6.3 ms, aggregate 3.8 ms, projection 0.8 ms); native 4.05 ms in the 053
gate (c7i, 1 worker).

## What Changes

1. An opt-in rule that rewrites `COUNT(*)` (or a count of the relationship or neighbour) grouped by the bound node
   or its properties, over one unfiltered single-table extension whose neighbour and relationship are otherwise
   unused, into a sum of a per-node degree column produced by a degree operator over the bound side.
2. The degree operator reads list lengths with visibility as 048 does, by batch, and feeds the existing aggregate.
3. Measured on bi03 and a no-harm set against native and the default sequence, with a noise cell and four forks.
