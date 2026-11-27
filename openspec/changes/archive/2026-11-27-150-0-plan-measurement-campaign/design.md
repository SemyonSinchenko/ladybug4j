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
- **Selectivity crossover maps** on types medium: density and nulls against mode. These locate
  where compiled stages win, instead of reporting single points.

## D2. Host roles and budget

Each host runs its native and Ladybug4j cells interleaved in one session. A phase list in
priority order runs under per-phase limits, so a host that runs short drops its last phases.

| Host | Role | Main phases (estimated hours) |
|---|---|---|
| A (c7i.4xlarge) | Startup, cold, AOT, JVM variants, research | Q1 grid about 3 h; Q2 AOT or Leyden cells about 3 h; break-even warm-up series (LDBC SF1 plus temporal A, 200 executions per fork, 3 forks, interpreted and adaptive) about 5 h; Graal JIT about 3 h; load mode about 1.5 h; AVX about 1 h; reserve 6 h |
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

### Final per-host phase plan (task 1.7, `benchmark/harness/remote/campaign150.py`)

Profiles `campaign150-a` … `campaign150-d` (the user's names for task 1.7; tasks.md said
`campaign150-0-*`) run through `remote.sh start-checkpoint <profile>` into `~/c150-<role>/` and
write `~/c150-<role>.DONE` (status, drops, java processes left) when they end; `remote.sh
done-checkpoint <profile>` prints it. Minutes are the cost model's estimates (`campaign150.py
plan`): steady-state windows per (query, mode, fork) of about 48 s at 1 worker and 30 s at 4 or
more for Ladybug4j and 26 s for native on LDBC SF1 (the 135.13 AWS step times), slower per
query for temporal from the 149 gate medians; class C and fan-out costs are guesses, class C
cells cap each fork at 600 s (`medium`) or 1800 s (`large`). Bound = 1.25 × estimate + the
slack of the phase's worst cell. Session bound 28 h; the planner drops the drop order's items,
lowest priority first, while the pending estimate exceeds the time left.

| Host | Phases in priority order (estimated minutes) | Nominal | After start drops |
|---|---|---|---|
| A | build 12, datasets 2, calibration 4, shared cell 10, cold-grid 148 (Q1: 14 one-factor variants, 3 datasets, 2 × 10 cold processes, native 1/4/8(/16 on SF1) warm and dropped cache, AOT cache trained per dataset), image 96 (Q2), breakeven 488 (series 200 × 3 forks, 4 workers, LDBC SF1 and temporal class A), calibration 4, q17-fork-states 39, graal-jit 490 (LDBC SF1 all 30 + temporal core, 1/8 workers, 2 rounds), load-mode 32, memory-pressure 112, avx 114, calibration 4 | 25.9 h | 25.9 h |
| B | build 8, datasets 2, calibration 4, shared cell 10, ldbc-sf1-r1 518 (3 modes × 1/4/8/16 × 2 forks + native), lsqb-sf1 60, fanout-modes 166, calibration 4, ldbc-sf1-r2 402 (1/4/8 only; 16 runs one round), vector-capacity 341 (with an in-phase 2048 cell), adaptive-threshold 218 (with an in-phase 10000 cell), attribution-sf1 19, best-of 209 (4 fresh forks), calibration 4 | 32.8 h | 27.3 h (drops vector-capacity:fanout, adaptive-threshold:3000, lsqb-sf1:long, ldbc-sf1-r2:t8) |
| C | build 8, datasets 2, calibration 4, shared cell 10, temporal-c 220 (Q8 first), temporal-a 673, temporal-b 64, calibration 4, temporal-large 326, profiles-c 20, crossover 159, best-of-temporal 130, calibration 4 | 27.1 h | 27.1 h |
| D | build 8, datasets 5 (waits up to 330 min for the SF10 build record, then stops the session), calibration 4, ldbc-sf10-r1 256, calibration 4, ldbc-sf10-r2 256, attribution-sf10 2, ldbc-sf10-t1 131, calibration 4 | 11.2 h | 11.2 h |

Deviations from the planning text, each for cost: the Graal temporal set is the 7 core class A
queries without controls (the break-even runs all 30 class A queries); Q2's driver checks row
counts against a native cell, not checksums; Q10 and
Q11 compare against an in-phase default cell, not native (native ratios of those queries come
from the main grid); host D has about 16 h of reserve that could take B's dropped items if LDBC
SF1 and fan-out were present there.

## D3. Harness additions (implementation in this change, before any host starts)

1. **Process start to ready.** The launcher records the fork's wall time from spawn to exit, and
   the time from its spawn instant to the worker's clock reading just before `Database.open`; the
   native runner does the same around interpreter start, library load and open. The kernel's
   process start instant is not used: on Linux it is derived from the boot time in whole seconds
   and was off by up to a second in the first native run.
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

## D4. AOT spike (AWS host A, time-boxed to about 4 hours, first phase of the campaign)

The goal is a GraalVM native-image of the benchmark worker that runs LDBC SF0.1 q01 in
interpreted mode with code generation excluded. Known blockers:

- **Vector API:** used by `AsciiVectorKernels` and `VectorHashFunctions`, and required by
  `StartupValidator`. It needs a scalar-only switch for the image.
- **Arrow C Data import through JNI** (`ResultDrain`): it needs JNI metadata, or a drain that
  reads the vectors directly.
- **FFM downcalls** (`NativeFile`: `pread` with `captureCallState`): they need foreign
  registration.
- **`arrow-memory-unsafe`:** it uses Unsafe and needs `--add-opens`.
- **The codegen classes:** they must be unreachable (Janino is gone since change 151.1; the
  ClassFile emitter still defines hidden classes).
- **JFR:** the worker's JIT facts are meaningless in an image.

Outcomes:
- **(a) It runs:** Q2 measures the image cold and warm, interpreted, on SF1 and temporal medium.
- **(b) It does not run in time:** the blockers are recorded with what each needs, and Q2 falls
  back to the Leyden AOT cache and Graal-as-JIT cells.

The spike runs on host A, not on the maintainer's laptop (decision of 2026-11-26), with GraalVM
Community for JDK 25. Its edits, such as a scalar-only switch or substitutions, live only in a
scratch copy of the tree on the host and are never committed. The spike keeps its build script
and its notes of what each blocker needed. Any engine change the image needs is a separate draft,
not part of this change.

### Spike outcome (2026-11-26, host A, about 25 minutes)

**Setup.**
- GraalVM CE 25.0.2+10.1, SHA-256 verified.
- `native-image --no-fallback` of a small driver over the distributable jar: it opens a
  database, then runs each query once cold and 50 times warm. The driver is used instead of the
  runner's worker, whose result drain imports through the Arrow C Data JNI library.
- Interpreted code generation (the default), so no class is defined at run time.
- Reachability metadata from the tracing agent (`-agentlib:native-image-agent`), on SF0.1 with
  q01, q02, q09, q14, q20 and q25.
- An image build takes about 1 minute 4 seconds; the binary is 107 MB.

**Blockers met:**
1. A C toolchain is needed: `gcc` and `zlib1g-dev`.
2. `Arena.ofShared` needs `-H:+SharedArenaSupport`. Without it, the first query fails with
   `UnsupportedFeatureError`.
3. `-H:+SharedArenaSupport` cannot be combined with `-H:+VectorAPISupport`. The build refuses.
4. `-H:+SharedArenaSupport` without Vector API support fails with 20 fatal errors: "After
   inserting all session checks call ... `AbstractLayout.varHandleInternal` was not inlined and
   could access a session". The engine's layout-derived `VarHandle` calls are not inlined, so
   Graal cannot prove them safe.
5. It works, in a scratch copy only, with the four `Arena.ofShared()` sites (`MemoryOwner` ×2,
   `ExecutionRegion`, `ResultStreamRegion`) as `Arena.ofAuto()` and their closes removed, plus
   `-H:+VectorAPISupport`. That turns the explicit native-memory lifetime into GC-driven release,
   which the project's memory contract forbids. It shows what an image needs, not a shippable
   form.

**Numbers.** One driver run per configuration, twice each, on the same c7i.4xlarge with C1E/C6
disabled; times in ms:

| Measure | Image SF0.1 | JVM SF0.1 | Image SF1 | JVM SF1 |
|---|---|---|---|---|
| `Database.open` | 8.7 | 252 | 15.3–15.6 | 270 |
| q01 first prepare | 40.6 | 315 | 59.0–59.5 | 325–352 |
| q01 first execution | 27.5 | 73.3 | 21.8–21.9 | 77.7–81.9 |
| q01 warm median | 1.26 | 2.37 | 3.03 | 3.27–3.34 |
| q02 warm median | 2.06 | 3.66 | 15.3 | 8.3–11.5 |
| q09 warm median | 1.31 | 1.22 | 4.06–4.31 | 1.62–1.65 |
| q20 warm median | 6.76 | 2.86 | 74.5–75.3 | 2.54–2.76 |
| q25 warm median | 0.84 | 0.69 | 4.43–4.50 | 1.14–1.52 |
| process wall time, 6 queries × 51 runs | 0.92 s | 2.12 s | 6.07–6.11 s | 2.71–2.76 s |
| peak RSS | 170 MB | 252 MB | 448–459 MB | 320–345 MB |

**Reading.**
- The image removes most of the start: open is 17–29× faster, the first prepare 5–8×, and the
  first execution 3×.
- Warm, without a JIT and without profile-guided optimization (Community), it is slower on every
  scan-heavy SF1 query: 1.8× on q02, 2.5× on q09 and 4× on q25. q20 is 27× slower, which is
  likely a Vector API path emulated rather than compiled, or a missed intrinsic. That is not
  attributed.
- The break-even is near the first dozen executions for small queries, and never for q20.

**Campaign follow-up (Q2).** The same driver and image run the whole LDBC SF1 set and temporal
medium class A, cold and warm, next to the JVM, on host A. A draft change for an image-capable
memory model (explicit arenas that an image supports) is proposed only if the maintainer wants
the image path.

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

## D7. Maintainer decisions (2026-11-26)

1. **SF10 host:** an r7i.4xlarge, tagged like the others: 8 cores, 16 threads, 123 GiB, a 496 GB
   disk, and the same Xeon 8488C as the c7i hosts.
2. **Native timing scope:** kept as is. Native times `execute` only, at v0.22.1 with the result
   materialized. Ladybug4j's first-batch and drain times are reported next to its total, with the
   result row count.
3. **GraalVM:** Community, both for the native-image spike and for Graal as a JIT.
4. **Workload contract:** the sparse and AML queries enter the committed temporal workload through
   the `benchmark/temporal-workload` spec delta.
5. **Python end to end:** out of scope (removed from Q7).
6. **Worker counts:** 1, 4 and 8, the physical cores. 16 runs only on LDBC SF1, to show the
   hyper-threading effect (agent's choice, as recommended).
7. **Budget:** no hard cost cap. The session is planned to fit in about 30 hours of wall time,
   using per-phase limits, priority order and the watcher's stop-after-`DONE`.
8. **Order:** change 150's scope discussion waits for the Q8 numbers.

The AOT spike runs on AWS host A instead of the laptop (D4).

## Open Questions

The maintainer's answers turn these into decisions D7.1–D7.8 (campaign) and D8 (change 150's scope), recorded here before any host starts.

### Campaign (answered on 2026-11-26; see D7)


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

**Sessions.** AWS, 2026-11-26 14:19 UTC to 2026-11-27 18:11 UTC; profiles `campaign150-a` to `-d`.
- Hosts A, B and C are c7i.4xlarge; D is the r7i.4xlarge. All are Xeon 8488C with C1E/C6
  disabled.
- Role A's image phase was rerun on D after role D finished (session `d-image`), without
  `-H:+VectorAPISupport` (see Q2).
- Report: `campaign150.py report` over the fetched sessions; raw data is in agent scratch.
- Stability verdicts: A, C and D stable. B's closing calibration drifted, so every B cell is
  labelled noisy.
- The per-cell noise rule ((p95 − median) / median > 0.05) labels most single cells noisy. The
  numbers below are therefore geometric means over whole query sets; single-query figures are
  indicative only.
- Ratios are Ladybug4j time over native time, so below 1 means Ladybug4j is faster. Native times
  `execute` only (D7.2).
- Every completed Ladybug4j result matches native. The four "differs" entries are Ladybug4j
  timeouts (class C, Q8).

**Q3 and Q5: warm, against native.** Geometric means, interpreted; eager in parentheses:

| Workload | 1 worker | 4 workers | 8 workers | 16 workers |
|---|---|---|---|---|
| LDBC SF1, 30 queries | 1.55 (1.53) | 1.00 (1.00) | 0.86 (0.86) | 0.67 (0.67) |
| LDBC SF10 (D), 30 | 1.34 (1.33) | 1.10 (1.12) | 0.96 (0.97) | — |
| temporal medium class A, 30 incl. a11–a15 | 0.41 (0.32) | 0.46 (0.38) | 0.48 (0.40) | — |
| temporal medium class B, 4 | 1.48 (1.09) | 1.55 (1.13) | 1.26 (0.91) | — |
| fan-out ladder, 24 | 1.67 (1.67) | — | 1.60 (1.59) | — |
| LSQB SF1, 2 (q2, q4; the long queries dropped by the plan) | 2.0 (2.0) | — | 2.8 (2.7) | — |

- **Slowest everywhere:** q03 (4–6×), q09 (3.3–3.8×), q17 and q19 (about 3–4×), on SF1 and
  SF10 at every worker count.
- **Temporal large** (100M edges, eager / native, raw results; the report omits this dataset):

  | Queries | 1 worker | 8 workers |
  |---|---|---|
  | a01, a07, a15 | 0.34–0.38 | 0.45–0.48 |
  | a11 (1 %) | 0.64 | 0.68 |
  | a12–a14 (0.1 % and below) | 0.91–0.95 | 0.98–1.07 |
  | controls | 0.06–0.20 | 0.06–0.20 |

  Native is at parity on the very sparse filters and slow on every full edge scan.
- **Best configuration (Q5, D6),** chosen per query from the main phases and confirmed on fresh
  forks:
  - LDBC SF1: geometric mean 0.90.
  - Fan-out: 1.59.
  - LSQB: 2.75.
  - Most LDBC choices are interpreted with vector capacity 1,024 at 1–4 workers, or eager at 8–16.

**Q4: compiled against interpreted.** Eager over interpreted, geometric mean:

| Workload | Eager / interpreted |
|---|---|
| LDBC SF1 (all worker counts) | 0.99–1.00 |
| LDBC SF10 | 1.00–1.02 |
| LSQB | 0.97–1.00 |
| fan-out | 0.99–1.00 |
| temporal medium class A | 0.78 (1 worker), 0.84 (4 and 8) |
| temporal medium class B | 0.72–0.74 |
| types-medium filters (Q7 crossover, 1 worker) | 1.03 |

- On types-medium filters eager is never better than interpreted: 0.97 at best (50 % string
  filters), 1.17–1.18 at worst (10 % `DOUBLE`, `TIMESTAMP` and `DECIMAL(18)` filters).
- Adaptive is within ±0.02 of eager, except temporal B at 1 worker (1.23, a late tier-up on short
  runs).
- **Reading:** compiled stages pay off only on predicate-heavy temporal regions. On LDBC, LSQB,
  fan-out and the typed filters, the interpreted kernels are as fast.

**Q1: startup and cold start.** Medians over 20 cold processes per query:

| Configuration | LDBC SF1 spawn-to-exit | Native | Ratio | Dominant phases (ms) |
|---|---|---|---|---|
| base, 4 workers | 1,107 ms | 164 ms | 6.8 | JVM to open 277, open 162, prepare 327, first execution 271 |
| 1 worker | 2,694 ms | 164 ms | 16.4 | prepare 873, first execution 627 (C1/C2 share the CPU) |
| 8 or 16 workers | 1,101–1,109 ms | 164 ms | 6.7–6.8 | as base |
| `-Xmx2g`, `8g`, `16g`, Parallel GC | 1,117–1,120 ms | | 6.8 | no effect |
| ZGC | 1,266 ms | | 7.7 | JVM start +105 |
| CDS off | 1,187 ms | | 7.2 | JVM start +59 |
| `AlwaysPreTouch` (8 GiB) | 1,158 ms | | 7.1 | JVM start +50 |
| JDK AOT cache, trained | 762 ms | | 4.7 | open 114, prepare 222, first execution 115 |
| page cache dropped | 1,968 ms | 1,725 ms | 1.1 | I/O dominates both |

- **Temporal medium:** 8.7× (4,484 against 514 ms; first execution about 3.3 s); 4.0 s with the
  AOT cache; 2.3× with a cold page cache.
- **SF0.1:** as SF1.
- **Break-even** (`--series 200`, 3 forks, 4 workers):
  - Temporal medium class A: Ladybug4j's cold cost is repaid within 200 executions for 19 of 30
    queries (adaptive) and 17 of 30 (interpreted), at a median of about 12 executions.
  - LDBC SF1: never, for 29 of 30 queries. In series mode warm Ladybug4j is not faster per
    execution at 4 workers, so its cold cost is never repaid.

**Q2: interpreter-only native image.** GraalVM CE 25.0.2, scratch automatic-arena hack (D4).
- `-H:+VectorAPISupport` segfaults in `AsciiVectorKernels.confirmEncoding` while binding a string
  literal. The images below are built without it, so the Vector API is emulated.
- On D, against the Temurin JVM on the same host, two rounds:
  - **LDBC SF1, 30 queries:** open 17 against 308 ms; warm 7.4× slower (geometric mean).
  - **Temporal medium class A:** warm about 41× slower, and the image run was cut at its 87-minute
    bound while the JVM took 7 minutes.
- **Reading:** the image removes the start, but without a JIT and with the Vector API emulated it
  is no runtime. An image path needs explicit arenas that an image supports, and scalar or
  image-safe vector kernels. That is a draft for the maintainer, not part of this change.

**Q6: LDBC SF10 (D).**
- Interpreted / native: 1.34 (1 worker), 1.10–1.11 (4), 0.96 (8).
- Code generation: 1.00–1.02 against interpreted, except q12 in eager (1.27–1.61; Q17).
- Every result matches native. The SF10 database is 6.3 GB.

**Q7: research cells.**
- **Graal as a JIT** (GraalVM CE 25.0.2 against Temurin C2):
  - LDBC SF1: 1.25–1.27 (1 and 8 workers, interpreted and adaptive).
  - Temporal class A core: 1.39.
  - C2 stays.
- **Load mode, 8 workers:**
  - LDBC SF1 throughput is 0.55–0.72 of native (155–344 against 285–485 executions per second
    at 1, 4 and 16 clients). Ladybug4j's p50 latency is lower, about 0.6 against 1.0 ms at 1
    client, but its worst p99 is 2×.
  - Temporal medium: 3.4× native at 1 client. Native timed out at 4 and 16 clients.
- **Memory pressure:** budgets of 4 GiB, 1 GiB and 512 MiB on LDBC SF1 at 4 workers change
  nothing (0.99–1.00). The SF1 working set fits below 512 MiB.
- **AVX2 against AVX-512:** 1.03 (LDBC SF1) and 1.04 (types medium; worst 1.33). AVX-512 helps a
  little.

**Q8: class C before change 150** (temporal medium, 1 worker; native at length 2 takes 91 s):

| Form | Ladybug4j / native |
|---|---|
| plain enumeration (controls, lengths 2–4) | 0.20–0.29: Ladybug4j 3.5–5× faster |
| time-respecting `all(...)` existence and count, length 2 | Ladybug4j timeout at 600 s, so at least 6.6× slower |
| same, lengths 3 and 4 | both engines time out |
| endpoint forms (`a.id < 1000`) | 10.1–21.4× slower (5.2–9.2 s against 0.25–0.88 s) |

- Temporal large class C (native, 8 workers): length-2 controls take 480–488 s; the predicate
  forms time out.
- **Reading:** enumeration is fast. The post-filter over `properties(rels(p), ...)` lists is
  Ladybug4j's weak spot, by more than an order of magnitude. Change 150 targets both, and its
  scope discussion now has these numbers.

**Q9, Q10, Q11: compile and sweeps.**
- **Compile time per region** (ClassFile, 151.1): median 0.76–0.83 ms on every dataset.
- **Cold first batch,** eager over interpreted: 0.96.
- **`codegen.adaptiveBatchThreshold`:** 1,000 gives 1.004 and 100,000 gives 1.011 (worst 1.45),
  against 10,000. The threshold does not matter.
- **`execution.vectorCapacity`** on LDBC SF1, against 2,048:

  | Capacity | 1 worker | 4 workers |
  |---|---|---|
  | 1,024 | 0.94 | 0.95 |
  | 4,096 | 1.16 | 1.12 |
  | 8,192 | 1.37 | 1.33 |

  The per-query oracle picks 1,024 for 45 of 60 cells. The fan-out sweep was dropped by the plan.

**Q12, Q14: profiler shares** (async-profiler, CPU samples, 1 worker):
- **Storage decode:**
  - temporal class A: 33–52 % (a01, a07, a08, a11–a15), 10–17 % (a09, a10);
  - types medium string scans and filters: 55–82 %;
  - LDBC SF1: 4–58 %, with q05 at 58 %.
- **Temporal adjacency** (149): 7–8 % on a01, a07 and a15.
- **String kernels:** 25–29 % on types medium string filters, 16.5 % on LDBC q05, at most 6.5 %
  on other LDBC queries.
- The `extend` and `vectorApi` frame patterns matched nothing; their patterns are too narrow,
  which is a kit gap.
- **Input to 151.5:** decode is above the 20 % "close fusion" line on the AML and window queries.

**Q13: b01/b02 sibling plans.** Adaptive over native:
- b01 (relay pair): 0.94–0.98.
- b02 (fan-in window): 2.03 at 1 worker.
- Class B is change 159's baseline: b02 is the slow shape.

**Q15, Q16: attribution.**
- q03 at SF1, 1 worker: 0.086 ms against native 0.020 (4.3×). Its single profiled execution
  spends about 13–52 % in `QUERY_PRIMARY_KEY_LOOKUP`, against 8–31 % in `SCAN_REL_TABLE`.
- q03h: 1.1 ms execution, 10 ms prepare.
- Prepare times of 3.5–17 ms per query (q07 17 ms) are visible in Q16. Those per-query rows are
  the 155 phase attribution.

**Q17: q12 fork states.** 16 forks per mode on host A: interpreted 6.37–6.86 ms, eager
6.47–6.92 ms, no slow fork. The 10-of-12 slow eager forks of change 151.1's gate did not
reproduce, so the slow state is session- or host-dependent, not backend-bound.

**Kit gaps found** (fix with the next use of the kit):
- the report omits temporal-large rows;
- the `extend` and `vectorApi` profiler patterns match nothing;
- break-even uses series medians, which misreads LDBC at 4 workers;
- the series phase spent about 5 hours on multi-second controls, including a14's control at its
  900 s fork cap;
- LSQB's long queries were dropped by role B's start drops;
- LDBC's server answers Python `urllib` with 403, so the build was fetched with `curl`.

**Proposed follow-ups**, for the maintainer to number and place:
1. Path-value post-filter cost (Q8 endpoint and `all(...)` forms), next to or inside change 150.
2. The four slow LDBC shapes q03, q09, q17 and q19, plus LSQB q2 and q4: an attribution change
   before 155.
3. Load-mode throughput and p99 latency at 4–16 clients on LDBC SF1.
4. Vector capacity 1,024 as the default or per-pipeline rule: evidence for 151.4.
5. Cold start: the JDK AOT cache in the distribution and the CLI (4.7× instead of 6.8× against
   native), and single-worker cold compile contention.
6. Native image: drop it, or plan an image-safe memory and kernel model.
