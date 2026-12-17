# Proposal

Depends on: 011-spill-probes-and-recursive-state.

Status: draft stub from change 011 (2026-12-16); the maintainer places it in the order table.

## Why

With spilling on, every buffer of spillable operator state takes a shared arena of its own (`REGION_SPILLABLE`
fallback, AGENTS.md "a buffer gets a segment scope of its own only by a rule": spillable state), so that spilling a
run returns its bytes at once. Each arena close is a VM handshake with every thread. 011's gate
(`gate-011-small-budget`, AWS c7i.4xlarge, LDBC-shaped SF1, 4 workers, 4 GiB budget, nothing spilled) counted
33 arena closes per execution of ic07 against 1 with spilling off, 196 for ic01, 4,009 for ic05, and times of
1.7-2.5x the spilling-off cell (ic07 0.4 -> 1.0 ms, ic01 11.3 -> 19.9 ms, ic05 4.6 -> 8.7 s). Spilling is off by
default, so the default configuration does not pay it; a database with a spill directory pays it on every query.

## What Changes

- One arena per sealed run (and one for each open run) instead of one per buffer: spilling a run closes one arena,
  a buffer closed before its run is retained until the run's arena closes, as region members are.
- Gate: LDBC-shaped SF1 and LSQB SF1 at 4 GiB, spilling on against off, within 10 % when nothing spills; the
  spill tests and their leak checks unchanged.

## Impact

`common` (memory), `processor`.
