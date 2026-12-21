# Proposal

Draft stub from change 056 (2026-12-20); the maintainer places it in the order table.

Depends on: 056-adapt-execution-to-observed-work (design D2).

## Why

013-5 kept `scheduler.splitEveryNodeTable` a measurement-only setting: at 8 workers it cost queries of 1-3 ms (q27
1.40). On the 054 tree the losses are gone (056 design D2: AWS c7i host A and r7i host R, 8 workers, interpreted, 4
rounds, noise twin with the setting on): LDBC SF1 geomean 0.64 off and on, LDBC-shaped SF1 1.03 and 1.02, LSQB SF1
0.96 and 0.96, scenario-medium 0.27 and 0.26; no query beyond 4 % slower with the noise twin agreeing; scenario hub
filters and `edge-aml-math` 0.85-0.94.

## What Changes

- Turn the setting on by default, or replace it by a size rule from table rows and threads if a 4-worker or 1-worker
  cell shows a loss.
- Gate: the same suites at 1 and 4 workers (not run in 056), noise cell, four forks.

## Impact

`processor` scheduler defaults, `ExecutionOptions`.
