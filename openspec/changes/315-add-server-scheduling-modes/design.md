# Design

## Context

Change 312 bounded the executions running at once with a first-come queue whose waits end after
the memory wait timeout. Change 314 put the engine behind a Bolt server. A server under more
clients than it can run needs to refuse early rather than let waits pile up, and the maintainer
needs a reproducible way to measure scheduling choices under many clients. The narrowed scope is in
the proposal.

## Decisions

### Bounded admission queue

`max_queued_queries` (public key, `DatabaseOptions.maxQueuedQueries`, default `0` = no bound, the
same convention as `max_running_queries`). In `QueryAdmission.acquire`, an execution that would
queue behind that many waiters fails at once with `LBJ-processor-admission-rejected`
(`QueryExecutionException.admissionRejected`); the status gains a `rejected` count, also in the
public `Database.AdmissionStatus`. The check is under the admission lock, so the bound is exact.
An immediate refusal was chosen over a shorter wait because a client that would wait behind a full
queue only adds latency; Bolt drivers retry transient errors in managed transactions.

The Bolt plugin maps the refusal to `Neo.TransientError.Request.NoThreadsAvailable`, a code from
Neo4j's public status-code list (read 2026-12-26) that drivers classify as transient. The server
counts it (`ladybug4j.queries.rejected`) and reports it in health.

### Server settings

No new server setting: the server passes `ladybug4j.database.options.<key>` to the database
(change 314), so `max_running_queries`, `max_queued_queries`, `memory_wait_timeout_ms` and
`threads` are already server settings; a scenario pins that.

### Load command

`BoltLoad` (server test sources, run by `:server:boltLoad` and `make server-load`) drives a running
server through the official Java driver 6.5.0: for each client count, that many platform threads
each loop on their own session, reading every record, through a warm-up and then a measured
period; it prints, per client count, completed and failed queries, queries and rows per second,
and p50, p99 and maximum latency. It is a client-side tool, so it measures what drivers see,
including Bolt framing and the driver; the engine-side profile stays with the existing harness.

### Local smoke (not a measurement)

Scope: the maintainer's laptop in the dev container, 12 logical CPUs, load average about 5 from
other work, CPU frequency not pinned; server distribution and load driver on the same host;
`benchmark-small`, `threads=4`; query `MATCH (p:Person)-[:knows]->(f:Person)-[:knows]->(g:Person)
RETURN count(*)`; 3 s warm-up, 10 s per cell, one run per cell. Same-tree repetition (default A
and B) shows the 1-client cell is not warm after 3 s (545 vs 1,351 qps); 4 and 16 clients repeat
within 2%.

| Cell | 1 client qps / p99 ms | 4 clients qps / p99 ms | 16 clients qps / p99 ms |
| --- | --- | --- | --- |
| default, run A | 545 / 4.15 | 3,728 / 1.97 | 4,910 / 6.14 |
| default, run B | 1,351 / 1.50 | 3,790 / 1.93 | 4,914 / 6.21 |
| `max_running_queries=4`, `max_queued_queries=64` | 555 / 4.05 | 3,664 / 2.07 | 4,813 / 5.61 |

Nothing was rejected. The bounded mode costs nothing visible at this scale, and nothing here says
which default a server should use; the full comparison (64 clients, the fair pool and the I/O
executor, at least four runs per cell, a HEAD-vs-HEAD cell, pinned CPU state) is draft 356 on the
maintainer's hosts.

## Non-goals

Fair scheduling between sessions, a separate I/O executor, a pluggable scheduler: draft 356.
