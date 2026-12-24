# Proposal

Draft stub from change 107 (2026-12-24); the maintainer places it in the order table.

Depends on: 107-keep-spillable-state-in-the-execution-region-until-it-spills (design D1, Gate), 042 (one arena per run
measured and removed), 093 (grant checks and copy counters).

## Why

With a spill directory configured and nothing spilled, LSQB SF1 q7 and q8 run at 1.13 and 1.10 of spilling off (AWS
c7i host C, 4 workers, 4 GiB, 2 rounds, noise twin 1.00-1.01, 2026-12-24). 107 kept spillable state in the execution
region until the first spill, under the bound the spill suites allow (a sixteenth of the query limit), and recovered
only 2 % (a quarter of the limit, which fails five small-limit spill tests, recovered 5-6 %). Arena closes explain
about 140 of q7's 344 ms difference; 107's attribution (design D1) found the spillable path allocating about twice as
many, smaller first buffers as the resident path for the same state.

## What Changes

- Attribute the remaining difference per consumer (hash-table partitions, accumulate tables, sort runs): first-buffer
  sizes, growth steps and grant checks with spilling on against off, by exact allocation counters.
- Candidate: spillable consumers size their first buffers and grow like the resident path, so spilling on allocates
  the same number of buffers when nothing spills.
- Second candidate (needs the maintainer, it changes the memory contract): an execution region that returns a spilled
  member's bytes before the execution ends, which would let 107's region membership drop its bound.
- Gate: LSQB SF1 q7 and q8 at 4 workers, 4 GiB, spilling on within 5 % of off with nothing spilled; spill suites and a
  1 GiB q7 cell unchanged in spilled bytes and read-back; noise twin, four forks.

## Impact

`common` memory (spill registration, owner arenas), `processor` spill consumers.
