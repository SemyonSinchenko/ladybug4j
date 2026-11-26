# Design

Draft for discussion. All cell counts and hours are planning estimates. "Cell" means one
(query, engine/mode, workers, configuration, fork) process of the change 102 runner or the change
103 native runner. Hosts are c7i.4xlarge (8 cores, 16 threads, 30 GiB, about 0.71 USD/h on demand
in us-east-1) unless stated otherwise.

## Context: what exists and what is missing

- **The runner already times the cold run:** `openNanos`, `prepareNanos` and
  `firstExecutionNanos`, plus a fork median, p95 and a phase split per measured run
  (`firstBatchNanos`). It runs every (query, mode, fork) in a fresh JVM, pins CPUs with `taskset`,
  accepts `--jvm-arg`, `--engine-option` and `--jfr`, and has a load mode with p50–p999 latency.
- **Checkpoint 135 measured cold start once:** on LDBC SF0.1, native took 114 ms, Ladybug4j
  1,869 ms, and Ladybug4j with a trained JDK AOT cache 1,139 ms. That covered one dataset, one
  worker count, the default heap, and no breakdown.
- **Missing:**
  - JVM startup itself: the timer starts at `Database.open`, and the launcher records no wall
    time.
  - First batch on the cold run.
  - Cold-from-disk runs (page cache dropped).
  - LDBC SF10.
  - Queries with very sparse edge filters.
  - Any AOT build.
- **Timing scope differs between engines.** The native runner times `lbug_connection_execute`
  only: at v0.22.1 the result is already materialized in a FactorizedTable when it returns. The
  Java runner times execute plus the full drain through the Arrow C Data import. For queries with
  large results, Ladybug4j's number includes result production that native's excludes. See
  Open Questions, campaign question 2.

## D1. Question catalogue

Each question names its comparator and the change that consumes the answer. "Now" means today's
code answers it; "baseline" means today's code gives the before-column of a later gate.

| # | Question | Comparator | Consumer |
|---|---|---|---|
| Q1 | Startup and cold start (below) | native, same host | new; 151 cold costs, 155 cold |
| Q2 | Interpreter-only AOT build (GraalVM native-image), cold and warm | JVM interpreted, native | new (D4) |
| Q3 | Fully warm interpreted Ladybug4j against native | native | 151, 155 (now) |
| Q4 | Interpreted against compiled (eager, adaptive), per query | same build | 151 ablation (now), 151.2 baseline |
| Q5 | Best Ladybug4j against native at SF1 scale, all workloads | native | 151, 155 (now) |
| Q6 | Code generation at SF10 scale | native, interpreted | 136 SF10 cell, 155 larger scales |
| Q7 | Research cells (below) | varies | new |
| Q8 | Class C enumerate-then-filter before 150 | native | 150 before-column |
| Q9 | Compile time per region and time to first generated batch of the backend in place (ClassFile once 151.1 is archived; 151.1 measures Janino against ClassFile in its own gate) | — | 151.2, 151.3 baselines |
| Q10 | `codegen.adaptiveBatchThreshold` sweep | default | 151.2 baseline |
| Q11 | `execution.vectorCapacity` sweep 1,024–8,192 at 1, 4 and 16 workers, fan-out included | 2,048 | 151.4 baseline (oracle per query) |
| Q12 | Decode share of extend time with async-profiler on a01, a07–a10 and the sparse set | — | 151.5 partial answer |
| Q13 | b01/b02 sibling plans against native | native | 159 baseline |
| Q14 | String-filter share on types medium and LDBC SF1 | — | 160 decision input |
| Q15 | q03h/q03 at SF1, 1 and 4 workers, with JFR worker-build share | native | 206 baseline |
| Q16 | JFR phase attribution of LDBC SF1 (prepare, scan, extend, join, aggregate, sort, export) | — | 155 |
| Q17 | LDBC q12 fork states (6.5–7 ms or 13–17 ms per fork, both stage backends; eager ClassFile forks slow in 10 of 12 against Janino 3 of 12, change 151.1 "Gate results"): at least 16 forks per mode, JIT logs of one slow and one fast fork | — | 151.1 open finding, 135.6.2 fork states |

**Q1 in detail.** Phases, measured separately:

1. process start until `main` (JVM boot; for native, Python plus `dlopen`);
2. `Database.open`;
3. first prepare;
4. first execution until its first batch;
5. full drain.

Factors are varied one at a time around a base (SF1, 4 workers, default heap, G1, page cache
warm), with a few interactions:

- workers: 1, 4, 8, 16;
- heap: ergonomic, 2 GiB, 8 GiB, 16 GiB, with and without `-XX:+AlwaysPreTouch`;
- GC: G1, Parallel, generational ZGC;
- class data: default CDS, no CDS (`-Xshare:off`), and a JDK AOT cache trained on the same
  workload (`-XX:AOTCacheOutput` / `-XX:AOTCache`, JDK 25 with method profiles);
- page cache: warm, or dropped before each process;
- dataset: SF0.1, SF1, temporal medium;
- code generation mode: interpreted, adaptive. Compile threads compete with the first query.

Each cell has 20 repetitions. The output is a cold-cost table and a "break-even executions"
number per query: the cold-cost difference divided by the warm per-execution difference to
native. That number states how many executions a user needs before Ladybug4j's warm advantage
pays for its start.

**Q5 "best Ladybug4j"** means the best configuration chosen per query from Q3, Q4, Q10 and Q11
on one fork set, then confirmed on fresh forks in a separate phase (D6). The workloads are:

- LDBC SF1, 30 queries;
- LSQB SF1;
- fan-out (all 24);
- temporal medium, classes A, B and C;
- the AML queries a06–a10;
- the new sparse set (D3).

Each runs at 1, 4 and 16 workers.

**Q7 research cells**, each small and labelled exploratory:

- **Graal as JIT** (`-XX:+UseGraalJIT` on a GraalVM JDK 25) against C2, warm interpreted and
  adaptive on LDBC SF1 and temporal medium. Partial escape analysis is where a JIT backend could
  differ by design.
- **Throughput and tail latency** in load mode: 1, 4 and 16 clients on a shared database, with
  native's per-query threads against Ladybug4j's shared scheduler. This is the "embedded server"
  view where the JIT and the shared page cache amortize.
- **Memory pressure:** budgets of 25 %, 10 % and 5 % of the SF1 working set. Report time, peak
  RSS and the managed memory errors, against native's buffer pool of the same size.
- **Vector width:** `-XX:UseAVX=2` against AVX-512 for the Vector API kernels that exist
  (input to 151.3).
- **Python end to end:** `ladybug4j` open plus the first query into a `pyarrow.Table`, against
  native's Python API `get_as_arrow`, for 1-row, 10k-row and 1M-row results. This is the path a
  user sees.
- **Selectivity crossover maps** on types medium: density and nulls against mode. These locate
  where compiled stages win, instead of reporting single points.

## D2. Host roles and budget

Each host runs its native and Ladybug4j cells interleaved in one session. A phase list in
priority order runs under per-phase limits, so a host that runs short drops its last phases.

| Host | Role | Main phases (estimated hours) |
|---|---|---|
| A (c7i.4xlarge) | Startup, cold, AOT, JVM variants, research | Q1 grid about 3 h; Q2 AOT or Leyden cells about 3 h; break-even warm-up series (LDBC SF1 plus temporal A, 200 executions per fork, 3 forks, interpreted and adaptive) about 5 h; Graal JIT about 3 h; load mode about 1.5 h; Python end to end about 1 h; AVX about 1 h; reserve 6 h |
| B (c7i.4xlarge) | LDBC and LSQB SF1, fan-out | LDBC SF1 × 3 modes × 1/4/16 workers × 4 forks about 8 h, plus native about 1.5 h; LSQB about 2 h; fan-out about 1.5 h; Q10 about 2.5 h; Q11 about 3 h; Q15 and Q16 about 1 h; best-of confirmation about 2 h; reserve 2 h |
| C (c7i.4xlarge) | Temporal and AML | temporal medium classes A, B and C × 3 modes × 1/4/16 workers × 2 forks, adjacency off and auto for class A, about 9 h; native about 2.5 h; temporal large class A and C core about 5 h; Q12 profiling about 2 h; Q13 and Q14 about 1.5 h; reserve 4 h |
| D (r7i.4xlarge proposed: same 8 cores, 128 GiB, about 1.06 USD/h) | SF10 | LDBC SF10 build with `lbug_cli` about 2–3 h; LDBC SF10 × interpreted/adaptive/eager × 4 and 16 workers × 2 forks about 12 h; native about 3 h; types large core about 3 h; reserve 3 h |

Estimated cost: 3 × 24 h × 0.71 USD plus 24 h × 1.06 USD, about 77 USD, plus EBS for SF10
(about 300 GB gp3 for the archive, CSVs and database, a few USD). Datasets are built on each host
in its first phase, or copied from one host's EBS snapshot to save hours.

**Rules:**
- Start a host only when its run is queued.
- Stop it only after its `DONE` marker, with no java process left. A timed-out watcher never
  falls through to a stop.
- Report every start and stop.
- C1E/C6 are disabled for the session and restored afterwards; the cpuidle state is recorded.
- Every sample's checksum must match native and across modes, or the sample is invalid
  (README invariant).

## D3. Harness additions (implementation in this change, before any host starts)

1. **Process start to ready.** The launcher records the fork's wall time from spawn to exit. The
   worker reports the JVM start instant (`ProcessHandle.current().info().startInstant()`) and the
   instant before `Database.open`. The native runner reports the same around interpreter start and
   `dlopen` plus `lbug_database_init`.
2. **Cold `firstBatchNanos`**, as the measured runs already have.
3. **`--drop-page-cache`:** `sync` and `drop_caches` before each fork. It needs passwordless sudo
   on the host and refuses otherwise. Both runners get it.
4. **`--cold-repeats n`:** n cold-only forks per cell, replacing the `--runs 1 --warmup-max 1ms`
   trick of the checkpoint scripts.
5. **`--series n`:** n timed executions without the warm-up stop rule, for warm-up curves.
6. **LDBC SF10:**
   - the pin `social_network-sf10-CsvBasic-StringDateFormatter.tar.zst` with SHA-256 in
     `datasets-manifest.json`;
   - `datasets.py ldbc --scale 10`;
   - build time and database size recorded in the build record.
7. **Sparse and AML extension queries** in `benchmark/harness/workload/temporal/`, through a
   `temporal-workload` spec delta:
   - edge filters keeping 1 %, 0.1 % and 0.01 % on a non-temporal property (amount bands,
     channel and currency);
   - the same sparse filters inside a two-hop extend;
   - a DECIMAL fee times rate score above a threshold within a 7-day window;
   - each with a `_ctl` control.
8. **Campaign scripts:** `campaign150-0.sh <role>` driving the runner phases per host, writing
   `~/c150-<role>/` and `~/c150-<role>.DONE`.
9. **Analysis script:** produces the D1 tables from the result JSONs. It lives under
   `benchmark/harness/` and is tested on a recorded sample.

## D4. AOT spike (laptop, time-boxed to about 4 hours, before the campaign)

The goal is a GraalVM native-image of the benchmark worker that runs LDBC SF0.1 q01 in
interpreted mode with code generation excluded. Known blockers:

- **Vector API:** used by `AsciiVectorKernels` and `VectorHashFunctions`, and required by
  `StartupValidator`. It needs a scalar-only switch for the image.
- **Arrow C Data import through JNI** (`ResultDrain`): it needs JNI metadata, or a drain that
  reads the vectors directly.
- **FFM downcalls** (`NativeFile`: `pread` with `captureCallState`): they need foreign
  registration.
- **`arrow-memory-unsafe`:** it uses Unsafe and needs `--add-opens`.
- **Janino and the codegen classes:** they must be unreachable.
- **JFR:** the worker's JIT facts are meaningless in an image.

Outcomes:
- **(a) It runs:** Q2 measures the image cold and warm, interpreted, on SF1 and temporal medium.
- **(b) It does not run in time:** the blockers are recorded with what each needs, and Q2 falls
  back to the Leyden AOT cache and Graal-as-JIT cells.

Any engine change the image needs is a separate draft, not part of this change.

## D5. What the campaign does not decide

- **150, 151.1–151.5, 159, 160 and 206 gates:** each still runs its own same-session gate
  against its implementation. The campaign's numbers are baselines and scope, cited with their
  session date.
- **The thesis verdict (151):** it needs 150. The campaign gives the A/B-class half and the
  class C before-column.
- **The LDBC parity verdict (155):** it needs 136–154. The campaign gives today's ratio and the
  phase attribution that sets 155's numeric target.

## D6. Selection bias of "best configuration"

Choosing the best of k configurations per query on the same samples biases the best-of ratio
downwards. The campaign chooses on one fork set (B and C hosts, main phases) and reports the
confirmation forks of a separate later phase. Default-configuration ratios are reported next to
it.

## Open Questions

The maintainer's answers turn these into decisions D7.1–D7.8 (campaign) and D8 (change 150's scope), recorded here before any host starts.

### Campaign (D7)


1. **Hosts:** three c7i.4xlarge plus one r7i.4xlarge for SF10 (same core count, 128 GiB), or a
   c7i.8xlarge (16 cores, 64 GiB) for SF10? Recommendation: r7i.4xlarge, so SF10 numbers compare
   with the other hosts' core count and the buffer pool fits.
2. **Native timing scope:** keep native's execute-only timing, which matches the materialized
   result at v0.22.1, and report Ladybug4j's first-batch time and drain time next to its total?
   Or drain natively inside the timer, which adds ctypes per-value cost to native? Recommendation:
   keep native as is, and report Ladybug4j execute-to-first-batch and execute-to-drained side by
   side, with the result row count. Large-result queries are then visible as such.
3. **GraalVM distribution:** Community (no profile-guided optimization) or Oracle GraalVM
   (profile-guided optimization, under the GraalVM Free Terms and Conditions licence)?
   Recommendation: Community for the spike; Oracle GraalVM only if the spike succeeds and PGO is
   the open question.
4. **Workload contract:** may the sparse and AML queries enter the committed temporal workload
   (a spec delta), or stay campaign-only?
5. **Python end to end:** in scope (needs the native Python package `real_ladybug` at v0.22.1
   pinned on the host), or dropped?
6. **Worker counts:** 1, 4 and 16 (all hardware threads), or 1, 4 and 8 (physical cores)?
   Recommendation: 1, 4 and 8, plus 16 only on LDBC SF1 to show the hyper-threading effect.
7. **Budget cap:** a hard 26 h safety `shutdown` on each host as a cost cap? That conflicts with
   "never stop with a run in progress". Or rely on per-phase limits ending each session by 23 h?
   Recommendation: per-phase limits only, plus watcher reports.
8. **Order:** this change runs after 149 and before 150. Should 150's scope discussion (forms,
   errors, dominance with a total window, generated step kernel; see the escalation of
   2026-11-26) wait for the Q8 numbers? Recommendation: yes, because Q8 shows how far
   enumeration really blows up at medium and large.

### Change 150 scope (raised 2026-11-26, before this change was drafted)

The 150 proposal was checked against the repository on 2026-11-26. The class C queries already
run today as `RECURSIVE_EXTEND ... trackPath` followed by a post-filter, so the rewrite has a real
target. Points to settle before 150 is fast-forwarded, each with the agent's default:

1. **Required forms.** All nine class C queries use `properties(rels(p), 'ts')[i]` plus a total
   window `properties(rels(p), 'ts')[length(p)] - properties(rels(p), 'ts')[1] < INTERVAL(...)`.
   The proposal lists the `properties(...)` form as optional ("if verified at the tag").
   Default: required, next to the `rels(p)[i].ts` form.
2. **Errors.** The proposal promises "the same errors" as native, but pruning skips evaluations
   that could raise. Default: rewrite only forms proven error-free, by change 135.15's rule.
   Comparisons qualify. Timestamp subtraction qualifies only where overflow is impossible.
   Otherwise the query keeps the unrewritten plan, and `EXPLAIN` says why.
3. **Dominance with a total window.** c01, c04 and c07 combine an increasing condition with a
   total-window bound. The state is then (first value, last value), and dominance is
   two-dimensional: (n, f', l') dominates (n, f, l) when f' >= f and l' <= l. That goes beyond the
   proposal's "no upper gap bound" case. Default: derive and prove the two-dimensional rule in
   150's design, or use the multiplicity-merging algorithm for those forms.
4. **Generated step kernel.** AGENTS requires a recursive step kernel to have its own
   requirement, tests and gate, and change 135.2's generated extend kernel was reverted.
   Default: 150 ships the rewrite, the state frontier, the counting and dominance algorithms, the
   use of the 149 adjacency, and a build-time step kernel. The generated kernel enters 150 only if
   it wins a measured gate; otherwise it becomes a 150.1 draft.
5. **Stale text.** "fails with the path-value placeholder until change 114 lands" is obsolete,
   since 114 is archived. "next to the native timings of change 103" conflicts with the
   same-session rule. Default: drop the first, and measure native in the same session.
6. **Where autonomous work stops.** The maintainer stopped the autonomous run before 150 on
   2026-11-26, and 150 waits for this discussion and for Q8's numbers.

## Results

To fill after the campaign.
