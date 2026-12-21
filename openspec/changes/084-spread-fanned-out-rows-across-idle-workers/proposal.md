# Proposal

Draft stub from change 056 (2026-12-20); the maintainer places it in the order table.

Depends on: 056-adapt-execution-to-observed-work (candidate C26, design D1).

## Why

Worker counts and morsels are fixed before a pipeline starts, from its source. When the rows come from a fan-out
after the source, the work lands on the workers that drew the heavy source rows, and the others idle. Per-pipeline
profiles (056 attribution: AWS host R, r7i.4xlarge, Temurin 25.0.4.1, the 054 tree, interpreted, 8 workers, 5 s warm-up then one profiled run per query, idle states not controlled, one session; indicative):

- LDBC-shaped ic12 at SF1: 132.8 ms, of which pipeline 1 runs 135.9 ms on one worker: one primary-key seed fans out
  through five extends to 20,242 rows inside one morsel. Native 114 ms at 8 workers (056 matrix, host A).
- LDBC-shaped ic04: 27.2 ms, pipeline 0 14.8 ms on one worker (one seed, three extends, 42,158 build rows); native
  12.5 ms.
- LDBC-shaped bi04: pipeline 0 69.8 ms wall at 115.5 ms CPU on 8 workers (1.7x): 1,460 places expand to 2,052,169
  comments into a hash-join build; the 051 hub replicas do not reach this pipeline.
- LSQB q3: pipeline 9 140.3 ms wall at 222.7 ms CPU (1.6x): 1,343 rows fan out to 753,570 probe matches.

Bound if each of these pipelines used its 8 workers fully: ic12 about 119 of 133 ms, ic04 about 13 of 27 ms, bi04
about 55 of 256 ms, LSQB q3 about 112 of 395 ms.

## What Changes

- Candidates, each measured against the others: cut a pipeline after an expanding operator whose observed output
  exceeds a threshold into an accumulated intermediate and a parallel pipeline over it (a counted materialization);
  extend 051's replicas to build pipelines and probe fan-out; a hand-off of fanned-out batches to idle workers through
  the scheduler (no work stealing pool: decision 124.14 stands until measured against).
- Gate: ic12, ic04, bi04 and LSQB q3 at 1, 4 and 8 workers against native and the same tree, noise cell, four forks;
  the LDBC regression set and LSQB unchanged within the noise band at 1 worker.

## Impact

`processor` (pipelines, scheduler hand-off or accumulate boundary), `main` (pipeline construction).
