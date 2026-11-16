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

### D5. Step inventory (task 1.1, instance A, 2026-11-16)

async-profiler 4.6 recorded `cpu` and `wall` at a 200 µs interval, one CPU, LDBC SF0.1, one
worker, over 20,000 executions per query after a 30 s delay. The single-query profiler prepares
the query again for every execution. Its planning share (93 % of q03's samples) is therefore
excluded: the table counts only samples outside `Connection.prepare`, as shares of the execution
samples. q03 is about 43 µs of CPU per execution.

| Step | q03 | q01 | q08 | q09 |
|---|---:|---:|---:|---:|
| Operator work (`getNextTuple` inclusive, sinks) | about 15 % | 25 % + build 7 % | 28 % + build 22 % | 23 % + build 15 % |
| Worker state: operator local states, vectors, layouts (`StreamingTask$Worker.create`) | 33 % | 17 % | 5 % | 9 % |
| Region chunk zero-fill (`ExecutionRegion.drawChunk`, `fill`) | 9.5 % | 9.7 % | 8.0 % | 9.3 % |
| Fingerprint checks: snapshot acquisition, collector, end of stream (`PageFile.requireUnchanged`, file attributes, header read) | 12.8 % + end | 7.0 % | 6.1 % | 7.0 % |
| End of production: collector check, governor and region close | 11.0 % | 6.0 % | 5.7 % | 7.0 % |
| Selection buffer of a flat single value per execution (`SelectionVector.allocateOwned`) | 6.8 % | | 1.1 % | |
| Hand-off to the scheduler and the result wait | 5.6 % + | 2.0 % | 1.4 % | 2.1 % |

### D6. Cut made, and the question left to the maintainer

- **Region members zeroed when handed out.** `ExecutionRegion` no longer zero-fills a 256 KiB
  chunk when it draws one. It zeroes each member slice when it hands it out. An execution uses a
  fraction of its chunks, so this removes most of the 8-10 % above. The contract "every slice
  reads as a zeroed buffer" is unchanged, and a test checks it over memory an earlier region
  dirtied.
- **Fingerprint checks, about 6-13 %.** `processor/pipeline-runtime` requires a check at snapshot
  acquisition ("Read-only snapshot execution"), before each published result batch, and before
  end of stream ("validate the checkpoint fingerprint before it publishes each result batch").
  Each check reads the file attributes and the header page. Native `v0.22.1` does neither, since
  it owns the file. Making the checks cheaper, by attribute-only checks or fewer of them, weakens
  the specified detection of external writes. That is a maintainer decision, not made here.
- **Worker state reused across executions (D2).** This is the largest remaining step on short
  queries: 33 % on q03, together with the selection buffers. Reusing worker contexts, result sets
  and operator instances across executions of a prepared statement is an ownership change across
  `processor` and `main`, and it is not made in this change.

### Gate result (2026-11-16): narrowed, D4's bar missed

Instance A, a script with the procedure of the earlier gates: the 130.1 tree (`t1301`) against
HEAD on LDBC SF0.1, under shallow idle states.

| Cell | HEAD / base |
|---|---:|
| 1 worker, two forks pooled, round 1 | 0.997 |
| 1 worker, two forks pooled, round 2 | 0.998 |
| 4 workers | 0.962 (q12 0.79, q03 0.81) |

Results were the same. D4's bar, one worker at least 15 % faster with the fixed spans halved,
is missed: the change made only D6's zeroing cut. The four-worker cell recovers q12's fixed cost
that change 129.3 recorded (q12 0.79). The change is archived narrowed to that cut, and its
spec delta states only the zeroing requirement.

The two larger levers of D6 go to change 131.1:
- reusing worker state across executions of a prepared statement;
- the fingerprint-check question for the maintainer.
