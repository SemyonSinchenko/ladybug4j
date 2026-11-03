# Design

## Context

See proposal.md, "Why". The state this design builds on:

- **Datasets.** LDBC SF0.1 is built and pinned. The SF1 manifest entry exists without an archive
  pin; the archive is 241,007,155 bytes (HTTP `content-length`, 2026-11-03). The temporal
  small, medium, and large databases build from the change 103 generator, with native baselines.
  The pinned `ladybugdb/lsqb-sf1` revision `8283a51` holds one prebuilt file, `lbdb/sf1.lbdb`
  (526,757,888 bytes, SHA-256 `84cd660c…`), and Parquet copies in a CSR layout.
- **Facts verified on 2026-11-03** (change 104.6 instance, released `lbug_cli v0.22.1`):
  - `sf1.lbdb`'s header reports storage version 47, so today's fetch refuses it.
  - At the tag, `Database` close runs a forced checkpoint unless the database is read-only
    (`forceCheckpointOnClose`, default true, `src/main/database.cpp:204`), and the header is
    rewritten with the current version. Older versions are read through version-gated
    deserialization.
  - Opening a copy read-write, running one `MATCH (n:Person) RETURN count(*)`, and closing left a
    version 49 file, 110,592 bytes larger, with no WAL or shadow file.
  - Two such conversions differ in 50 bytes, all in pages 128,507–128,508.
  - Native counts on the result: 11,000 Person, 3,809,607 Message, 452,586
    `Person_knows_Person`.
  - Ladybug4j opened the result and counted Person and Message, and a Message–Person–City
    two-hop join. A whole-table edge count failed with `LBJ-processor-count-rel-table`, as it
    should.
- **Runners.** The Java runner times `execute` plus the full Arrow drain. The native runner times
  `lbug_connection_execute` only; at the tag the result is complete when it returns. Neither
  runner can run concurrent clients.
- **Kit.** The change 104.6 session kit (`session.py`, `attribution.py`) places measured
  processes on one logical CPU per physical core and keeps core 0 for the controller. A
  `c7i.4xlarge` has 8 physical cores, so 7 can be measured.

## Goals / Non-Goals

**Goals:**
- One report that says, per query shape and data size:
  - the gap to native at 1 and at all workers;
  - the input size at which more workers pay off;
  - whether eager compilation beats the interpreter;
  - how much of the wall time is fixed per execution.
- One report that says how Ladybug4j and native behave as concurrent clients grow, and which
  per-query worker policy serves a loaded server best.
- Every number reproducible from committed scripts and pinned data.

**Non-Goals:**
- Choosing the adaptive policy itself; this change produces its inputs.
- Tuning anything that the measurements point at.
- Comparing numbers across the two instances.

## Decisions

### D1. Datasets and scales

Measured: LDBC SF0.1 and SF1, LSQB SF1 (converted), and temporal small, medium, and large.

- **SF1** is pinned by a one-off download of the archive. The existing build makes it, and its
  table counts are captured natively.
- **LDBC query texts stay identical across scales.** A query whose literals select nothing at SF1
  is reported with its zero row count, not edited. Per-scale literals were rejected because the
  queries would then differ between scales, and the scale comparison would compare different
  queries.
- **LSQB is converted, not rebuilt.**
  - Alternative: load the published Parquet with `lbug_cli`. Rejected for now: those files
    target the `icebug-disk` table format (change 47's manifest note), so they would need a new
    schema and COPY script, which is more surface than one pinned open-and-close.
  - The conversion is verified by version and native counts, because its bytes are not
    reproducible (Context).

### D2. LSQB queries

The nine LSQB queries are vendored verbatim from the LDBC `lsqb` repository at commit `3e455f6`
(Apache-2.0; NOTICE kept), from its `ladybug/` directory. Upstream already writes them for this
schema (relationship tables named `<From>_<rel>_<To>`, directed KNOWS, `id()` comparisons), so no
adaptation is made; each file's git blob SHA-1 is recorded in `workload/lsqb/provenance.yaml`. All
nine run natively, including q7 (OPTIONAL MATCH) and q8 and q9 (negated patterns), and agree between
1 and 4 threads (captured 2026-11-03). Queries that need features Ladybug4j lacks stay in the set and
are reported `unsupported`.

### D3. Load mode

- **One process per engine and mode.**
  - Java: one fresh JVM opens the database once, with `n` client threads, each with its own
    connection and prepared statements.
  - Native: one worker process with `n` Python threads, each with its own native connection.
    `ctypes` releases the interpreter lock during foreign calls, so native executions overlap.
- **The client order is shared.** It comes from a seeded generator defined once, with committed
  test vectors that both runners reproduce. Then the Java and native runs issue the same query
  sequence per client.
- **Latencies go into per-client primitive arrays**, bounded by the measurement time, and are
  merged after the clients stop. No histogram library is added. The JDK and a sort suffice.
- **Verification.** Every execution is verified, as in measurement mode. The native clients
  verify under the interpreter lock, which serializes that part. Their verification time per
  client is recorded, and a native throughput is labelled harness-bound when verification exceeds
  5 % of a client's time.

Alternative: a separate load-generator tool. Rejected because the runners already own query
files, checksums, documents, and CPU placement.

### D4. Two instances, two phases

Both instances run phases 0–2 (build, datasets, calibration 1), their own phase, and a closing
calibration. Each instance's numbers are compared only with each other. Both instances are
`c7i.8xlarge` (16 physical cores, so up to 15 measured). The maintainer orders them.

- **Instance A, phase 13, scale map.** Measurement mode, one fork, at least 10 s of warm-up, 30
  measured runs or 60 s:
  - LDBC SF0.1 and SF1 (30 queries), LSQB SF1, and temporal medium and large;
  - native at 1, 2, 4, and 8 threads;
  - Ladybug4j interpreted at 1, 2, 4, and 8 workers, and eager at 1 and 8;
  - then the change 104.6 attribution over SF1 and LSQB (q01, q03, q08, q09, and the supported
    LSQB queries) in its four settings, with an added 8-worker setting.

  Placement adds "eight": one logical CPU each of physical cores 1–8. The budget is 8 hours. If
  it runs short, temporal large drops first, then the eager settings, then the 2-worker settings.
- **Instance B, phase 14, server view.** Load mode on LDBC SF1:
  - two mixes: interactive (the 30 LDBC queries on SF1) and analytic (LSQB q2 and q4 on
    LSQB SF1), see the decisions below;
  - 1, 2, 4, 8, and 16 clients;
  - three per-query worker policies (1, 4, and 15 workers, mirrored by native threads);
  - 30 s of warm-up and 60 s of measurement per cell, on cores 1–15;
  - about 2.5 hours.

  A query that runs longer than 60 s natively at SF1 leaves the mixes and is reported.

**Maintainer decisions, 2026-11-03 (after the LSQB smoke, task 1.4).** In Ladybug4j at 1 worker,
LSQB q2 and q4 run (4.9 and 5.9 s, both matching native); q1 took 257 s for its first run and hit
the 600 s process limit; q3 fails at the default 4 GiB per-query memory limit; q5 and q6 need
`id()`; q7 needs OPTIONAL MATCH; q8 and q9 need pattern expressions. The maintainer approved:
- q2 and q4 run in every LSQB setting and form the analytic load mix;
- q1, q3, and q5-q9 run under a long-query policy: 3 runs after no warm-up, at 1 and 8 workers
  (and native threads), with a 30-minute process limit; q3 is reported as failing at the memory
  limit, with no new per-query memory option; q5-q9 are reported unsupported;
- phase 13 runs in priority order, so an overrun cuts its tail: the core grid (1, 4, 8 workers
  and threads), the attribution, the 2-worker settings, the eager settings, temporal large last;
- the server view has two mixes, interactive (the 30 LDBC queries on SF1) and analytic (LSQB q2
  and q4 on LSQB SF1): one load run opens one database, so a mix across both cannot run;
- the LDBC SF1 archive download and build (task 1.1).

**Instances, 2026-11-03.** The maintainer provided two `c7i.4xlarge` instances (8 physical
cores each, so 7 measured) instead of two `c7i.8xlarge`. The widest worker setting is therefore one
worker per logical CPU of cores 1 up to 8: 7 workers on these instances (the "wide" placement), in
the scale map, its attribution, and the long-query policy. The server view's "every measured CPU"
policy is 7 workers per query, on cores 1-7. Instance A (the change 104.6 instance, which holds
every dataset) runs phase 13; instance B runs phase 14.

**Per-query policy, 2026-11-03 (found in phase 14).** In both engines the thread count is a
property of the database, shared by all its connections. Phase 14's policies are therefore pool
sizes: its 1-worker cells run every client's queries on one thread (Ladybug4j 12.8 and 12.9
executions/s with 1 and 16 clients on SF1, native 77.4 and 77.5). Phase 16 adds the policy D4 meant:
a pool of every measured CPU with each query capped at one worker (Ladybug4j
`--one-worker-per-pipeline`; native `--threads-per-query 1`, a new load-mode option that calls
`lbug_connection_set_max_num_thread_for_exec` on every client connection), for both mixes and 1-16
clients, followed by a final calibration (phase 17). Ladybug4j has no per-query cap other than one
worker, so a "4 per query on a pool of 7" policy is not measured.

### D5. What each table informs

| Table | Informs |
|---|---|
| Worker crossover by input size and query shape | a worker-count policy, adaptive or fixed |
| Eager against interpreted per scale | change 107's tiering threshold |
| Fixed against growing parts per scale | whether startup and teardown work is worth a change |
| Bench wall against query-event wall (drain after production) | result shape: materialized or streamed |
| Throughput and p99 per policy and client count | the server's per-query worker policy |
| Gap to native per scale and under load | the parity gate (change 149) and the project's positioning |

### D6. Validity rules and the gate

- **Calibrations.** A number is used only from a stable session, under the noise rule.
- **Correctness.** A query whose Ladybug4j checksum differs from native's at the same scale is
  excluded from every table and reported as a defect. A mismatch in the 30 LDBC queries at SF1
  stops the phase for the maintainer.
- **No performance pass/fail threshold.** The gate is the maintainer's decision from the report,
  recorded with its date.

### D7. Decision gate outcome (maintainer, 2026-11-03)

The maintainer accepted the session report with its noise (session 1047b's +12.5 % calibration
step and the LDBC cells' spreads) and chose option C: the analytic query features move forward,
right after the code-generation foundation (changes 105-107), and every later draft is
renumbered in execution order. The new order (former numbers before 2026-11-03 in parentheses):
nested value vectors 108 (125), lists and arrays 109 (126), recursive extend runtime 110 (127),
variable-length paths 111 (128), STRUCT, MAP and UNION 112 (137), node and relationship values 113
(138), path values 114 (139), `WITH` 115 (141), `OPTIONAL MATCH` 116 (143), `EXISTS` and `COUNT`
subqueries with pattern expressions 117 (145, scope extended), and a new change 118 for `id()`;
the other drafts follow in their former relative order as 119-152. Dependencies that would now
point forward were cut: change 110's edge-step hook starts on change 105's kernel ABI, change
116's left join starts non-spilling and change 141 makes it and change 117's mark and count joins
spill. A worker-count policy, a plan investigation for LSQB q1 and q4, and bounded startup work
remain candidates without a number.

## Risks / Trade-offs

- [The native runner times only the execute call; Ladybug4j also drains through Arrow] → The scale
  map reports Ladybug4j's query-event wall (to the end of production) next to its bench wall, and
  states the asymmetry in every gap figure.
- [Interpreter-lock serialization understates native throughput] → Verification time per client
  is recorded and harness-bound numbers are labelled (D3). The mixes return small results
  (counts and short row lists).
- [LSQB queries can take seconds to minutes per execution] → They run under the fork timeout and a
  60 s measurement cap. Over-long ones leave the load mixes (D4).
- [The SF1 build and the conversion add session time] → They run in phase 1 under its bound and are
  verified by counts. Phase 1 alone is restartable.
- [A pinned conversion widens "Prebuilt database acceptance"] → Only a manifest-pinned source
  version converts, only with the pinned `lbug_cli`, and only into the git-ignored build cache.
  Ladybug4j itself still never writes a database.
- [Two instances drift differently] → Neither instance's numbers are compared with the other's.
  Each phase compares only within its instance and session.

## Open Questions

- Whether LDBC SF10 joins a later session. It is out of this change (proposal, "Non-goals").

## Session report

### Dataset smoke (task 1.4, 2026-11-03)

Scope: the change 104.6 `c7i.4xlarge` instance, this change's working tree, bench jar
`interpreted` and the native runner, one fork, one run without warm-up at 1 worker or thread, on
CPU 1. These runs check status and correctness only; their times are cold and are not reported.

- **LDBC SF1** (built from the pinned archive, 610,877,440 bytes; 31 native table counts in the
  manifest): all 30 queries are `ok` in both engines, and every Ladybug4j result has native's row
  count and order-insensitive checksum. Only q07 returns zero rows at SF1.
- **LSQB SF1** (converted): q2 and q4 are `ok` and match native's capture. q1 took 257 s for its
  first run and hit the 600 s process limit; q3 fails with `LBJ-processor-memory-limit`; q5 and q6
  are `unsupported` (`LBJ-function-unsupported-builtin`, `id()`); q7 is `unsupported`
  (`LBJ-parser-unsupported-clauses`, OPTIONAL MATCH); q8 and q9 are `unsupported`
  (`LBJ-parser-unsupported-expressions`, pattern expressions).

### AWS sessions (task 4.1, 2026-11-03)

Scope: two `c7i.4xlarge` (Xeon Platinum 8488C, 8 cores x 2 threads, us-east-1f, on-demand,
Ubuntu 26.04.1, JDK 25.0.4.1+1; the VM exposes only the nominal 2.4 GHz), this change's working
tree (HEAD 63a3f49 plus uncommitted kit and runner changes), placement as in D4 (controller on
core 0; one logical CPU per measured core; "wide" = cores 1-7). Raw data:
`.agents-memory/104-7/aws/` (not authoritative).

| Session | Instance | Phases | Calibration JMH median (spread) | Native median | Verdict |
|---|---|---|---|---|---|
| 1047a | A | 0, 2, 13 (4.9 h, no tier cut), 15 | 4,631 ns (0.4 %) -> 4,556 ns (0.8 %), -1.6 % | 303.2 -> 299.5 ms | stable |
| 1047b | B | 0, 2, 14 (1.6 h), 15, 16 (0.5 h), 17 | 4,472 -> 5,026 -> 5,032 ns (<= 0.1 %), +12.4 %, +12.5 % | 293.1 -> 330.9 -> 331.6 ms | not stable |

Session 1047b slowed by 12-13 % in both calibrations after calibration 1 and stayed there
(steal time negligible), so its numbers are labelled noisy and no decision rests on them alone.
Every phase 14 and 16 cell ran both engines back to back in alternating order, so ratios between
the engines within a cell are less exposed than absolute numbers.

**Correctness.** No Ladybug4j result differs from native's in any cell of either session (rows and
order-insensitive checksum).

**Scale map (session 1047a).** Geometric means over the queries both engines measured: gap =
Ladybug4j median / native median; speedup = the engine's 1-thread median / its median at this
count. One fork, at least 10 s of warm-up, 30 runs. Spread is (p95 - median) / median per cell:
LDBC cells have a median spread of 26 % (SF0.1) and 35 % (SF1), so 292 of 300 and 277 of 300 of
them are noisy under the noise rule; LSQB (median spread 2 %), temporal medium (5 %), and temporal
large (3 %) are mostly facts (14 of 20, 10 of 20, 8 of 10 cells).

| Dataset | Queries | Gap at 1 | Gap at 7 | Ladybug4j speedup at 7 | Native speedup at 7 | Eager / interpreted at 1 and 7 |
|---|---|---|---|---|---|---|
| LDBC SF0.1 | 30 | 8.7 | 3.3 | 0.30 | 0.11 | 0.87, 0.86 |
| LDBC SF1 | 30 | 7.3 | 3.7 | 0.41 | 0.21 | 1.03, 0.91 |
| LSQB SF1 (q2, q4) | 2 | 10.8 | 13.1 | 4.31 | 5.23 | 1.04, 1.02 |
| Temporal medium | 2 | 3.5 | 3.2 | 3.35 | 3.12 | 1.02, 1.00 |
| Temporal large | 2 | 3.4 | 3.0 | 4.50 | 3.95 | not run |

Per query at 1 thread: LSQB q2 3.80 s against 1.57 s natively (2.4x), q4 4.34 s against 89.8 ms
(48x), q1 224 s against 165 ms (1,361x; 250 s at 7 workers, so it does not scale); q3 fails at
the per-query memory limit (native 3.9 s); q5-q9 are unsupported. Temporal medium: 32 of 34
queries are unsupported (18 patterns, 8 expressions, 5 clauses, 1 built-in function).

**Attribution at scale (session 1047a; 1 000 runs for LDBC, 30 for LSQB).** Shares of the
query-event wall time:

| Dataset, 1 worker | Wall | Caller CPU | Result wait | Join wait | Rest | Root production end | Handshakes |
|---|---|---|---|---|---|---|---|
| SF0.1 q03 | 0.21 ms | 3 % | 94 % | 0 % | 12 % | 86 % | 26 % |
| SF1 q03 | 0.82 ms | 9 % | 92 % | 0 % | -0 % | 54 % | 24 % |
| SF1 q08 | 1.71 ms | 8 % | 26 % | 66 % | -1 % | 22 % | 17 % |
| LSQB q2 | 3.91 s | 1 % | 0 % | 99 % | -0 % | 0 % | 0 % |
| LSQB q4 | 4.63 s | 0 % | 0 % | 100 % | -0 % | 0 % | 0 % |

At 7 workers on LDBC SF1, q03 takes 2.09 ms and q08 8.83 ms (2.6x and 5.2x the 1-worker wall); on
LSQB, q2 and q4 take 0.94 s and 1.00 s (4.2x and 4.6x faster), still with no production-end or
handshake share above 2 %.

**Server view (session 1047b, noisy).** Executions per second over 60 s, interpreted, SF1
interactive mix (30 LDBC queries) and LSQB analytic mix (q2, q4):

| Mix | Policy | 1 client | 4 clients | 8 clients | 16 clients |
|---|---|---|---|---|---|
| interactive | pool 1 (phase 14) | 12.8 / 77.4 | 12.7 / 74.3 | 12.7 / 75.8 | 12.9 / 77.5 |
| interactive | pool 7, all 7 per query (14) | 31.3 / 149.3 | 49.8 / 361.6 | 49.2 / 393.9 | 49.4 / 396.6 |
| interactive | pool 7, 1 per query (16) | 10.8 / 68.4 | 37.1 / 272.1 | 61.5 / 459.3 | 62.3 / 457.7 |
| analytic | pool 7, all 7 per query (14) | 0.9 / 5.7 | 1.2 / 6.7 | 1.1 / 6.5 | 0.9 / 6.2 |
| analytic | pool 7, 1 per query (16) | 0.2 / 1.1 | 0.6 / 4.1 | 1.1 / 7.0 | 1.0 / 6.8 |

(Ladybug4j / native.) The pool-1 analytic cell with 16 clients timed out by design in Ladybug4j:
its queue of 5 s executions on one thread outlasts the 30 s stop window. Native verification never
exceeded 0.3 % of a client's time, so no native cell is harness-bound.

Reading (for the decision at task 4.2):
- **Fixed per-query cost dominates every LDBC query even at SF1.** At SF1 the 30 queries still take
  milliseconds; the end of production is 54 % of q03, and more workers make them slower in both
  engines (Ladybug4j 0.41x at 7 workers, native 0.21x).
- **On second-scale joins the fixed cost vanishes and workers pay off.** LSQB q2 and q4, and the
  temporal queries, are 96-100 % join or result work, and Ladybug4j scales 3.4-4.5x at 7 workers,
  close to native (3.1-5.2x).
- **The remaining gap at scale is per-row work and plans, not overhead.** Temporal 3.0-3.5x and
  LSQB q2 2.4x are execution gaps; LSQB q4 (48x) and q1 (1,361x, no scaling) point at plan or
  operator choices, such as how the joins are ordered or whether a worst-case-optimal intersect
  runs.
- **Eager compilation gains nothing at any scale** (0.86-1.04x), in line with change 104's K4.
- **Under load, one worker per query is the better server policy for Ladybug4j at 8 or more
  clients** (62 against 49 executions/s on SF1, noisy session), and native's throughput is 6-8x
  Ladybug4j's in every cell.
- **Coverage is the main gap for analytics.** Ladybug4j runs 2 of 9 LSQB queries and 2 of 34
  temporal queries; the rest need `id()`, OPTIONAL MATCH, pattern expressions, path patterns, and
  more of the function library.
