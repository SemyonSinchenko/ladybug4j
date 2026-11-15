# Design

## Context

Change 124.15 attribution: `.agents-memory/124-15/aws/checkpoint3-a/recordings-a/attribution`
(scratch; the committed record is the table in the proposal and the inventory below).

## Decisions

### D1. Step inventory first

Every step of the setup, end and handshake spans gets a duration per execution (medians over
1,000 executions per query, 1 and 4 workers), recorded here before any cut.

### D2. Reuse across executions of a prepared statement

State whose shape depends only on the plan (worker contexts, result-set descriptors and chunks,
operator instances that can reset) is kept by the prepared statement between executions and reset,
not rebuilt, under the existing ownership rules (no retained lease past an execution).

### D3. Budget

A test bounds the fixed cost of a one-row query (median time outside operator work) at the value
the step inventory supports after the cuts.

### D4. Gate (at most 60 minutes)

Accept: SF0.1 one-worker geomean at least 15 % faster, the four attribution queries' fixed spans
at least halved, no query slower beyond the noise rule.
