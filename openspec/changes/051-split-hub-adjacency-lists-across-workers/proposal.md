# Proposal

Draft stub from change 013-4 (2026-12-17); the maintainer places it in the order table.

Depends on: 013-4-form-stages-and-probe-shapes (hub profiles taken there).

## Why

A morsel of a node scan is a node range, and a worker expands every adjacency list of its range. When a few nodes
own most edges, one worker expands them alone. Evidence (013-4; AWS c7i.4xlarge host A, C1E/C6 off, Temurin
25.0.4.1, scenario-medium, plain JVM over the bench jar after 013-3, 12 runs of which the medians count, one
session, indicative only): scenario `hub-sparse-1e-1-d01` took 47.7 ms at 1 worker and 41.3 ms at 8, and
`hub-sparse-1e-1-d16` 162 ms and 157 ms; the 16 hubs of the scenario generator sit at node offsets 0-15, inside
the first morsel, so one worker expands their 4 million edges whatever the thread count. Splitting node tables
into more morsels (013-5's `scheduler.splitEveryNodeTable`) cannot help: the smallest morsel is 2,048 nodes.

## What Changes

1. A split of one bound node's adjacency list across workers once its degree passes a threshold: the extend hands
   CSR list ranges, not node ranges, to idle workers (work stealing or a degree-aware morsel plan from CSR
   offsets), keeping factorization and selection semantics.
2. The hub ladder of the scenario set measured at 1, 4 and 8 workers against the current extend (HEAD-vs-HEAD noise
   cell, four forks), with LDBC and LSQB as the no-harm check.
