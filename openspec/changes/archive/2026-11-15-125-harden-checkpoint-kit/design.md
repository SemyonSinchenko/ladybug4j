# Design

## Decisions

### D1. Process groups

Every step starts its command in a new process group (`start_new_session=True`); a bound, a
timeout or a stop sends SIGTERM to the group, then SIGKILL after a grace period, and the kit
waits until no process of the group remains before it records the step.

### D2. Datasets per profile

Each profile lists the datasets its phases read; the `datasets` phase builds exactly those.

### D3. One option table per cell kind

LDBC, typed, load and series cells take their options from one table; a ratio pairs only cells
of the same kind, and the report flags a pair whose windows differ.

## Implementation notes (maintainer decisions 2026-11-15)

### D1: where the step self-test runs

`session.py --self-test` drives `Session.step` with a fake runner that forks a child ignoring
SIGTERM, through a phase-bound cut, a timeout, a stop (a signal during the wait), a normal exit
that leaves the child running, and a group that survives the kill (recorded `leftover`, failed).
It starts processes, which `tools/offline_check.py` forbids for every verifier of `check`, so it
runs outside `check`: `remote.sh start-checkpoint` runs it on the instance before the session.
After a normal exit, processes left in the group are ended and listed in the step marker without
failing the step (a build may leave a compiler daemon).

### D2: the phase table

`PHASE_DATASETS` in `checkpoint2.py` names the datasets each phase reads; a profile's `datasets`
phase builds their union in `DATASET_BUILDS` order, and the offline check fails for a phase
without an entry. 124.15 profile A built temporal `medium` and `large` and typed `medium`
because its name fell through to profile B's list.

### D3: windows, flags, and cells that cannot fit

- `WINDOWS` (`ldbc`, `typed`, `recorded`) in `checkpoint2.py` serves the cells that are a side of
  a ratio; codegen3's adaptive cells and their recorded interpreted and eager baselines take the
  windows of their dataset's kind. `recorded` stays for cells that are no side of a ratio.
- The report compares the windows each result document records (`settings`: warm-up, window,
  spread, runs, measurement, and the load windows) for every gap, ratio and cross-session pair,
  and lists every pair that differs in "Pairs with different windows".
- Before a runner cell starts, the kit computes its longest time from its windows (queries x
  modes x forks x (maximum warm-up + maximum measurement + 5 s), or a load cell's warm-up and
  measurement) and skips it, recorded in `<cell>.skipped.json`, when that exceeds what is left of
  the phase; the phase goes on with its next cell. The runner has no deadline, so a cut cell
  writes no document. The estimate is pessimistic (an LDBC cell at the LDBC windows: about 45
  minutes worst case, about 7 measured), so late cells of a long phase may be skipped that would
  have fit; accepted by the maintainer.

### Expected minutes

From the 124.15 phase and step times (`EXPECTED` in `checkpoint3.py`). B's codegen3 becomes about
135 minutes (typed cells about 18 minutes each at the typed windows, SF1 cells about 8),
lsqb-temporal at least 300 (temporal `medium` 77 minutes at 1 worker, temporal `large` hit the
60-minute step timeout), idle-b about 65; their bounds are raised to 150, 330 and 75, and the drop
savings of `codegen3:adaptive` and `lsqb-temporal:t7` to 80 and 100. B then needs about 18 hours,
more than its 15-hour bound, so the kit's rule changes: the never-dropped phases' expected minutes
must fit the session bound (the drop order covers the rest), and no phase may be expected to
outlast its own bound. The maintainer decided on three instances within 12 hours each for change
136 (its design D1 records the split).
