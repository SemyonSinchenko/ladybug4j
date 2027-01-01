# Proposal: Trim the adaptive cost per execution

Status: draft stub, from change 446 (2027-01-01). Not attributed; not implemented.

## Why

Change 446's attribution of LDBC q27 measured warm loops per mode in one JVM each (AWS c7i host C, cpuidle
C1E/C6 disabled, JDK 25.0.4, ldbc-snb-sf1, µs per execution, ranges over repeated 1 s windows). q28 carries
an adaptive cost of about 30 µs per execution that neither fixed mode pays:

| query | workers | interpreted | eager | adaptive |
|---|---|---|---|---|
| q28 | 1 | 152-172 | 162-175 | 179-197 |
| q28 | 2 | 140-144 | 155-179 | 159-177 |

q27 and q16 showed no such cost (q27 adaptive 762-805 against 790-847 interpreted). A fixed cost of this size
is 15-25 % of a query of 150 µs, so it matters for short point queries, not for the suites' geomean.

## What changes (candidate)

1. Attribute the 30 µs: per-execution setup of adaptive state (path-choice taps, warm-in bookkeeping, demand
   records, stage bindings) against the work of the query's few batches; JFR allocation and CPU samples
   over a warm loop of q28 per mode.
2. Remove or defer what the attribution shows, for example state created per execution that could live per
   prepared statement, or timing a batch when an execution has too few batches for any choice.

## Gate

q28 and the other sub-millisecond LDBC queries at 1 and 2 workers, adaptive against interpreted, with a
noise cell; LDBC and the compute workload within noise.
