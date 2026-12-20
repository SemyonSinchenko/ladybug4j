# Proposal

Draft stub from change 048 (2026-12-19); the maintainer places it in the order table.

Depends on: 048-implement-count-rel-table (design D1, timing table).

## Why

048 executes `COUNT_REL_TABLE` as the sum of the bound nodes' visible degrees, reading CSR list headers by morsels of
bound offsets. Native (`count_rel_table.cpp` at `v0.22.1`) returns the relationship table's total row count from its
metadata (`getNumTotalRows`) for a whole node table without reading lists. On LSQB SF1 (AWS c7i, 2 forks, smoke) the
Tag-to-Message count takes 0.136 ms at one worker against native's 0.012 ms; about 0.05 ms of it is the per-query
floor (`RETURN 1`) and about 0.07 ms the degree read.

## What Changes

1. Decode the relationship table's committed row-count fields at storage version 49, verified against the pinned
   source and a fixture manifest entry, and return them for a whole-table count when no row of the table is hidden.
2. Keep 048's degree sum for hidden rows and for table kinds native also counts by visible rows.
3. Measured against native and against 048 on the same host, with a HEAD-vs-HEAD noise cell and four forks.
