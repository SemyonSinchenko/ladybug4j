# Design

## Context

See `proposal.md`. Facts of the tree that shape the approach:
- The `spike` subproject has tests only (Arrow/FFM/Janino/Vector API feasibility from stage 01)
  and Janino on its classpath; the JMH build logic (`build-logic/.../JmhPlugin.kt`, presets
  `smoke` and `full`) already serves other subprojects.
- Change 103 shipped `datasets.py temporal|capture-temporal`, `native_runner.py`
  (`make native-bench`), the temporal workload and its `small` captures. Change 102 shipped
  `make bench-run` (Java runner, same result document).
- The released `liblbug` and `lbug_cli` exist for x86-64 Linux only, and the native target is
  x86-64 (`openspec/README.md`), so the instance is x86-64.
- On 2026-11-01 the maintainer's laptop (i5-1335U) ran its performance cores near 1.3 GHz of
  4.6 GHz under load on AC power; timings drifted about 3.5×. No laptop timing is a fact.

## Goals / Non-Goals

**Goals:** every number in this change comes from one session on one dedicated instance,
with its noise measured in the same session; the spike answers the execution-model
questions; the change 103 baseline and a first Ladybug4j-against-native snapshot exist in
one comparable format.

**Non-Goals:** see `proposal.md`.

## Decisions

### D1. Instance
- **`c7i.4xlarge`** (Intel Xeon Sapphire Rapids, 8 physical cores / 16 vCPU, 32 GiB, AVX-512,
  on-demand about 0.71 USD/h in `us-east-1`; verify the price when ordering). Alternatives:
  - `c6i.4xlarge` (Ice Lake, same shape, about 0.68 USD/h): acceptable fallback.
  - `c5.4xlarge` (Skylake/Cascade Lake, about 0.68 USD/h): rejected. Heavy AVX-512 code lowers
    the core frequency there (license levels), which biases the Vector API variants and adds
    noise exactly where the spike measures.
  - `c7a.4xlarge` (AMD Genoa, 16 physical cores without SMT, about 0.82 USD/h): cleaner core
    isolation, but its AVX-512 is double-pumped and less representative of the Intel servers
    most deployments use; kept as the second-machine option for a later session.
  - `m7i.4xlarge` (64 GiB, about 0.81 USD/h): only if `large` must also run in Ladybug4j,
    which this change does not do.
- 32 GiB holds the largest working set here: `large` is about 7 GB of CSV and a database of
  about 6.5 GB, measured natively only for classes A and B.
- **Storage:** one 100 GiB `gp3` root volume (datasets about 25 GB, build and caches about
  10 GB).
- **OS:** Ubuntu 26.04 LTS amd64, the container's base, so the glibc that runs the released
  binaries and the tool versions match the development container. Ubuntu 24.04 LTS is the
  fallback; the kit needs only `python3` ≥ 3.12, `make`, `zstd`, `util-linux` (`taskset`),
  `tmux`, `rsync`, `git`, `curl`, and a pinned Temurin JDK 25 tarball verified by SHA-256.
- **Downloads:** besides the pinned JDK, datasets, and release assets, phase 0 downloads the
  Gradle distribution (pinned by version) and the Maven artifacts (checked by
  `gradle/verification-metadata.xml`); accepted by the maintainer on 2026-11-01.
- **Access:** the maintainer orders the instance and hands over a one-time SSH key and the
  address; the agent works as `ubuntu` through `ssh`/`scp`/`rsync`, inside `tmux`, so a dropped
  connection does not stop a phase. The instance is the agent's for the session window only.

### D2. CPU placement and noise
- Nitro 4xlarge instances expose no P-state or C-state control, so frequency cannot be fixed;
  noise is measured instead (D3).
- At session start the kit records `lscpu -e`, `/proc/cpuinfo` flags, kernel, microcode,
  `nproc`, memory, the instance type from the instance metadata service, and `/proc/stat`
  steal time before and after each phase.
- Placement, from the `lscpu -e` core map: logical CPU 0 and its SMT sibling are left to the
  OS, the controller processes and `tmux`. A measured single-threaded process is pinned to
  one logical CPU of core 1; a 4-thread run to one logical CPU of each of cores 1–4. The SMT
  siblings of measured CPUs stay idle. No two measured phases overlap; nothing else runs.
- The JMH spike uses the same single CPU as the 1-thread runs.
- Cold-path runs (`ColdPathRunner`) use one logical CPU of each of cores 1 and 2, so the JIT
  compiler threads do not share the query thread's CPU, as on a multi-core server (accepted by
  the maintainer on 2026-11-01).

### D3. Noise rule
- **Calibration** at the start, middle and end of the session: (a) one fixed JMH benchmark
  of the spike (variant 1, depth 4, `INT64`, in-cache), `full` preset; (b) the change 103 query
  `a03_window_sum_50pct` on `small`, native, 1 thread, 30 measured runs.
- A session is **stable** when each calibration's median stays within 3 % of the first
  calibration's and its run-to-run spread `(p95 - median) / median` is at most 5 %.
- A measured number is a **fact** when its session is stable and its own spread is at most
  5 % (JMH: score error at 99.9 % below 5 % of the score). Every other number is reported
  with the label `noisy` and its spread, and no decision rests on it.
- If the first calibration fails the rule, the session stops after recording why; the
  maintainer decides whether to replace the instance.

### D4. Session plan and budget (8 hours)
Phases run in this order; each has its own `timeout` and writes its outputs and log before
the next starts. Planned times are upper bounds.

| # | Phase | Bound |
|---|---|---|
| 0 | provision, sync, build bench jar and spike JMH jar, `:benchmark:test`, `:spike:test` | 40 min |
| 1 | datasets: LDBC SF0.1, temporal `tiny`/`small`/`medium`/`large`; pin and capture comparison | 50 min |
| 2 | calibration 1 | 15 min |
| 3 | native baseline: `small` and `medium` × threads 1, 4; `large` classes A, B × 1, 4; LDBC SF0.1 × 1, 4 | 120 min |
| 4 | spike full grid, adaptivity sweeps, cold path, `-XX:-UseSuperWord`, one `PrintInlining` diagnostic run | 135 min |
| 5 | calibration 2 | 15 min |
| 6 | Ladybug4j LDBC SF0.1: `interpreted`, `eager`, `tiered` × 1, 4 workers; temporal `small` coverage | 75 min |
| 7 | repeats: one query per class natively at `small`, five LDBC queries in Ladybug4j, three spike cells | 30 min |
| 8 | calibration 3, collect, copy results back | 15 min |

Total bound: 8 h 15 min (phase 4 grew by 15 min for the adaptivity sweeps on 2026-11-01). If a phase overruns, the kit skips to the next phase and records the
skip; phase 7 is dropped first, then phase 6's 4-worker half.
- Runner settings: `--forks 2` for native and Java runs (two cold entries, pooled warm
  statistics); warm-up and measurement at the runner defaults; `--fork-timeout 600s`.
  Class C at `medium` is expected near 1–2 min per execution at 1 thread; the defaults then
  give a few measured runs, which is recorded as such.
- `large` runs classes A and B only: class C path counts grow about 100× from `small`, which
  exceeds any per-fork timeout this session can afford.

### D5. Results handling
- Raw outputs (result documents, JMH JSON, JFR files, logs, instance facts) are copied back
  into `.agents-memory/104/aws/<session date>/`; nothing raw is committed.
- `design.md` records the summarized numbers with their spread and label, the instance
  facts, and the session's stability verdict. A number without a spread is not recorded.

### D6. Kill criteria (accepted by the maintainer on 2026-11-01, K1–K7 as written)
Evaluated on facts only (D3), single thread, in-cache unless stated.
- **K1 fusion:** fused plain Java (variant 2) beats the tuned interpreter (variant 1) by at
  least 1.3× at depth ≥ 4 on at least two of `INT64`, `DOUBLE`, `DECIMAL(18,2)`, timestamp
  arithmetic. Otherwise code generation is limited to aggregation and scan-predicate kernels,
  and changes 105 and 107 are re-scoped.
- **K2 memory-bound:** on the CSR gather and hash-probe shapes, fusion keeps at least 1.1×.
  Otherwise changes 122 and 123 lose their code-generation motivation and are re-scoped.
- **K3 explicit SIMD:** variant 3 beats variant 2 by at least 1.2× after C2 on a fixed-width
  comparison or arithmetic shape, and its pre-C2 cost repays within the same batch count as
  variant 2. Otherwise no explicit Vector API code outside kernels with a decision record.
- **K4 cold path:** a compiled region repays its generation and compile cost within 256
  batches of 2048 rows at depth ≥ 4. Otherwise change 107 compiles only regions of queries
  that already ran longer than the measured break-even.
- **K5 backend:** the ClassFile API backend is chosen for change 105 only if it compiles at
  least 2× faster than Janino with no run-time loss above 5 %; otherwise Janino stays.
- **K6 kernel form:** the per-value static method is inlined in every measured loop, and
  hand-inlined code is at most 5 % faster. Otherwise change 105 must emit kernel bodies
  inline.
- **K7 adaptivity:** over the adaptivity sweeps (D8), compare three policies per cell: the best
  single fixed variant, the per-cell best (the bound of any adaptive policy), and the simplest
  rule on facts known when it is taken (expression depth, vector form available, selected
  fraction, nulls) fitted on the sweeps. Adaptivity holds when the per-cell best beats the best
  fixed variant by at least 1.2× on at least a quarter of the sweep cells and the rule keeps at
  least 80 % of that gain (geometric mean over the sweep cells); on the `mix` cells the adaptive
  chooser (variant 6) must also stay within 5 % of the better of variants 2 and 3 on each batch
  density measured alone. Otherwise execution does not choose a variant per batch: change 107
  tiers by run length only (interpreter, then one compiled form), and change 105 emits one flavor.

### D7. What the Ladybug4j snapshot is
The phase 6 numbers are facts about Ladybug4j at this commit, not the change 148 gate: no
target is fixed and no decision rests on them beyond aiming changes 105–116. Native times
exclude result reading while Java times include Arrow export, drain and checksum (change 103
D5); every comparison states this bias, which favors native.

### D8. Spike and kit as built (tasks 1–2)
- **One description, three emitters.** The typed `Expr` tree (checked factories) becomes a
  `StagePlan`: an unshared copy of the tree, node numbers in column-at-a-time order, literal
  constant slots, referenced columns. `JavaEmitter` emits variants 2 and 3 for Janino;
  `BytecodeEmitter` emits variant 4 with the ClassFile API into a hidden class. Variant 1's
  kernel for each operator is that operator alone, emitted by `JavaEmitter` and compiled once per
  distinct source per JVM, which models change 105's build-time generated interpreter. Kernels
  are per-value static methods on primitives (`Kernels`, `Mem`); the `INLINE` kernel form spells
  the same bodies out in the source, the K6 control.
- **Error-order protocol.** The reported error is the lowest-numbered failing node, at the lowest
  row where it fails. A loop records the first row per failing node without throwing and may skip
  the rest of a row (or, in the interpreter, of a chunk) after an error; everything skipped has a
  higher number, so the report is the same as column-at-a-time evaluation.
- **Flavors per batch.** Every generated stage has one method per null flavor (no nulls in any
  referenced column, or some) and selection form, chosen per batch from exact facts; each method
  stays far below the JIT's huge-method limit.
- **Variant scope.** Variant 3 has vector blocks only for `ROWS` filters and projections whose
  nodes are columns, literals, checked `ADD`/`SUB` of 64-bit integers, `DOUBLE` arithmetic,
  comparisons, and `AND`, on ALL and BITMASK selections; INDEXED selections, batch tails, and any
  block where a reached lane overflows run the scalar body. 64-bit `MUL` (checked through
  `multiplyHigh`), rescaling, `DEC128`, and `CASE` have no vector form, so cells containing them
  are not measured in variant 3. Variant 4 emits `ROWS` stages only. The memory-bound shapes run
  in variants 1 and 2, which is what K2 compares.
- **Spike simplifications (no engine semantics follow from them).** `INTERVAL` is microseconds
  (the grid's intervals have no month part); `DEC64` overflow is the `INT64` range, not precision
  18; `DEC128` has `ADD`, `SUB`, and comparisons; data holds no NaN; `BOOL` exists only as a
  predicate's truth.
- **Grid.** `Grid.CELLS` lists 54 cells chosen along each axis of the proposal, not the cross
  product (thousands of cells, about 200 h at two forks). Values are seeded uniform random;
  selectivity comes from quantile thresholds over all rows of the first batch; the `mem` working
  set spans 256 MiB; `idx` and `bits` select half the rows unless the cell names a fraction.
- **Adaptivity sweeps (K7).** `Grid.SWEEP_CELLS` lists 40 cells: `lin`/`linf` chains of only
  `ADD`/`SUB` (vectorizable at every depth) at depth 1, 4, 8 × ALL, BITMASK 50/10/1 %, INDEXED
  50/10/1 %; nulls 0/10/50 % × depth 1, 4 on `DOUBLE`; cache or main memory × depth 1, 4, 16; and
  four `mix` cells whose batches cycle through ALL and BITMASK 1, 10, 50 %. They run in variants
  1–3 (variant 3 not on INDEXED, where it is variant 2) and the `mix` cells also in variant 6,
  whose fixed rule takes vector blocks from 25 % selected rows; the sweeps measure where the
  crossover really is. They replace the one-axis selection-form, null, and main-memory cells of
  the earlier grid that they cover.
- **Tiering replay.** The compile-or-interpret decision needs no extra runs: from a cold-path
  run's compile cost, warm interpreter time, and per-batch times, the cost of "interpret the first
  N batches, then compile" for a query of L batches is `N · t_interp + compile + Σ_{i<L−N} t_i`
  (the compiled stage's batch times counted from its compilation). The report evaluates it for
  N ∈ {0, 16, 64, 256, never} and L ∈ {16, 64, 256, 1 000, 10 000} and names the threshold for
  change 107. `GridPlan` prints the cells with their
  applicable variants and the kernel-form, `-XX:-UseSuperWord`, cold-path, calibration, and
  repeat subsets; the session takes them from it.
- **Measurement settings.** Grid runs: 2 forks, 3 × 1 s warm-up, 5 × 1 s measurement, `-prof gc`
  (ten samples per cell; the 99.9 % score error is below 5 % only when the sample deviation is
  below about 3.3 % of the score). Calibration (a): the `full` preset. Cold path: a fresh JVM per
  run, 5 repeats per cell and backend; the interpreter is warmed first (30 000 batches), since its
  kernels are shared; `jdk.Compilation` is recorded with no threshold and the first successful
  level-4 compilation of a generated method is mapped to a batch index by wall clock; break-even
  is the first batch count from which the compiled stage's cumulative time, compile included,
  stays at or below the warm interpreter's, over 50 000 batches. Class unloading: 2 000 stage
  classes per backend, then collection.
- **Correctness before timing.** Every JMH setup compares the variant with the row reference on
  the first batches and fails instead of measuring a wrong variant; `VariantEquivalenceTest`
  checks every variant and kernel form on every cell, on tail batches over sliced buffers whose
  validity starts mid-word, with each selection form, nulls, empty selections, and both error
  rates; `AllocationBudgetTest` asserts zero bytes per steady-state batch for every variant.
- **Kit.** `benchmark/harness/remote/`: `provision.sh` (packages of D1, Temurin 25.0.4.1+1 by URL
  and SHA-256), `session.py` (phases of D4 with per-phase and per-step timeouts, resumable,
  instance facts and placement of D2, steal per phase, calibrations and verdict of D3, drop
  order of D4), `remote.sh` (sync, provision, start in `tmux`, status, fetch).

### D9. Per-execution overhead (finding, 2026-11-02)
The LDBC warm medians time `execute` of a prepared statement plus the drain; planning is outside
them. Local JFR attribution of ten regression queries (1 thread, thousands of executions each) puts
the warm gap to native in three places, none of them the execution model:
- per-value work in dictionary string scans (`Column.copyStrings` → `copyBytes`: a page pin, a
  small `MemorySegment.copy`, and metrics per value; per-value bit-packed offset decode on sparse
  references): 40–89 % of samples in 8 of 10 queries;
- rebuilding worker and operator state on every execution, with scratch at full batch capacity
  (`RelTableScanState` allocates about 96 KB per relationship scan): up to 65 % in q03;
- native buffer allocate and free per execution: up to 19 % in q08.

A prepared execution allocates 343–752 KB of heap. Changes 104.1–104.3 take these up, measured by
`LdbcExecutionBenchmark` (main JMH source set), whose AWS baseline is recorded in this session.

## Risks / Trade-offs

- [The instance's frequency varies with neighbors and turbo] → measured by D3; the session
  reports `noisy` rather than hiding it.
- [The spike is not ready when the instance is ordered] → the instance is ordered only after
  tasks 1–3 pass locally; the maintainer is told when that is.
- [A phase overruns] → per-phase timeouts and the drop order of D4.
- [One machine type] → AVX-512 on Sapphire Rapids only; ARM and AMD are later sessions with
  the same kit.
- [The H1 verdict of change 103 is spec-literal `rejected` (node-group zone maps), pending the
  maintainer] → this change measures class A regardless; the verdict does not change the plan.

## Session report

### Instance and session (D1, D2, D4)
- `c7i.4xlarge`, on demand, `us-east-1f`; Intel Xeon Platinum 8488C (Sapphire Rapids), microcode
  `0x2b000670`, 1 socket, 8 cores / 16 threads, one NUMA node, AVX-512 (F, DQ, CD, BW, VL, IFMA,
  VBMI, VBMI2, VNNI, BITALG, VPOPCNTDQ, BF16, FP16) and AMX; 32 GiB; 120 GiB EBS root; Ubuntu
  26.04.1 LTS, kernel `7.0.0-1014-aws`; Temurin `25.0.4.1+1`.
- Core map: logical CPU `n` and `n + 8` share core `n`. Placement: core 0 (CPUs 0, 8) for the OS,
  `tmux`, and the controllers; single-thread runs and the JMH spike on CPU 1; 4-thread runs on CPUs
  1–4; cold-path runs on CPUs 1–2 (maintainer decision, 2026-11-01); siblings 9–12 idle.
- Phases 0–8 ran 2026-11-01 22:43 – 2026-11-02 03:17 UTC; phase 3 reached its 120 min bound after
  `small` and LDBC (class C at `small` already takes up to 38 s per run). Phases 9 (native scaling,
  classes A and B at `medium` and `large`) and 10 (calibration 4) were added by the maintainer and
  ran 08:28 – 11:18 UTC; phase 11 (the per-execution baseline of changes 104.1–104.3) ran 11:19 –
  11:31 UTC. Steal time was at most 223 ticks (2.2 s of CPU summed over 16 CPUs) in any phase.
- Kit fixes during the session: drops only after a real overrun; the pinned `liblbug` fetched in
  phase 0; the LDBC archive fetched with curl (the LDBC server answers HTTP 403 to Python's default
  `urllib` client, so `datasets.py ldbc` cannot download it on a clean machine); a capture
  comparison only after a successful capture.
- Raw outputs: `.agents-memory/104/aws/2026-11-01/` (identical to the instance's copy).

### Calibrations and stability (D3)
| Calibration | Time (UTC) | (a) JMH median, spread | (b) native `a03` median, spread |
|---|---|---|---|
| 1 | 11-01 22:49 | 4 885 ns, 0.5 % | 320.8 ms, 0.8 % |
| 2 | 11-02 02:36 | 4 815 ns, 0.8 % | 316.5 ms, 2.2 % |
| 3 | 11-02 03:17 | 4 795 ns, 0.8 % | 315.2 ms, 1.7 % |
| 4 | 11-02 11:18 | 4 518 ns, 0.3 % | 295.4 ms, 0.2 % |

Calibrations 1–3 (phases 0–8) stay within 2 % of each other. Calibration 4, after eight idle hours,
is 7.5 % (JMH) and 7.9 % (native) faster than calibration 1; both measures moved together, which
points at the instance's frequency, not at either workload. Under the D3 rule as written this makes
the session unstable. **The maintainer decided on 2026-11-02 that the session counts as stable**;
every number below is labelled `fact` or `noisy` by its own spread only, and the phase 9 numbers
are read with the calibration 4 drift in mind (up to about 6 % between calibrations 3 and 4).

### Cross-machine determinism
`tiny` and `small` regenerated on the instance matched their CSV pins. The 34 workload captures
re-taken at `small` with `liblbug` (1 and 4 threads) equal the committed ones in rows and both
checksums. The LDBC SF0.1 database built with the pinned release matches its build record.

### Reading the baseline (change 103, D10)
- **Class C (H3).** At `small`, the valid time-respecting paths barely grow with the length bound
  (count form: 3 872, 4 047, 4 085 at lengths 2, 3, 4), while the enumerated endpoint pairs of the
  control grow about 3× per hop (6 889, 21 381, 54 477) and native time grows with them (see the
  class C table). Native cost follows enumerated paths, not valid ones, consistent with the
  confirmed H3 verdict (the pairwise condition filters already enumerated paths). Class C was not
  run beyond `small`: at `medium` a single execution exceeds the session's per-fork timeouts.
- **Scaling.** Classes A and B scale almost linearly with the data: 8–11× the time per 10× the
  transfers from `small` to `medium` and from `medium` to `large` (scaling table). At `large`, `b02_fan_in_window` exceeds the 600 s fork timeout and
  `b02_fan_in_window_ctl` fails natively with "Buffer manager exception: Unable to allocate
  memory! The buffer pool is full and no memory could be freed!" at the library's default buffer
  pool; both are native facts at the tag, recorded as such.
- **4 threads** roughly halve the class C times at `small`; LDBC SF0.1 queries take
  milliseconds, so their 4-thread runs mostly measure fixed costs.

### Reading the Ladybug4j snapshot (D7)
All 30 LDBC SF0.1 queries return `ok` in all three modes with 1 and 4 workers. The geometric mean of
Ladybug4j against native is about 19× at 1 worker and 6× at 4 workers, with the D7 bias (Java time
includes Arrow export, drain, and checksum; native time excludes result reading) favouring native.
The three modes are within about 10 % of each other, so expression evaluation is not where
Ladybug4j loses time. The gap is largest on the shortest queries: D9 attributes it to per-value
string-scan work, rebuilt execution state, and native buffer churn, taken up by changes 104.1–104.3.
Only 2 of the 34 temporal queries run in Ladybug4j today (both about 4× native, 2 runs each, noisy).

### Decision (task 5.4)
**Kill criteria**, evaluated on facts only:
- **K1 fusion: holds.** Fused plain Java beats the tuned interpreter by 1.38–1.65× (`INT64`),
  1.98–2.20× (`DOUBLE`), 1.41× (`DEC64`), 1.52–1.54× (timestamp) at depth ≥ 4 in cache; `CASE`
  cells reach 2.6–3.5×. Exception, unexplained: `DEC128` at depth 16, where fused is 2.5× slower
  (its loop method is 1.7 KB of bytecode, far below the huge-method limit; register pressure or a
  C2 bailout are the candidates).
- **K2 memory-bound: fails.** The CSR gather keeps 1.29× in main memory, but the hash probe in main
  memory loses (0.86×). Changes 122 and 123 lose their code-generation motivation for probe-shaped
  regions and are re-scoped when they are planned.
- **K3 explicit SIMD: fails.** After C2, Vector API blocks beat fused scalar by up to 3× on dense
  fixed-width shapes (and 5–6× on nullable `DOUBLE`, through word-at-a-time validity), but they lose
  on sparse selections (0.67–0.85× on BITMASK 1–10 %), and their pre-C2 cost never repays: the first
  batch takes 24–43 ms and about 0.4–1 ms per batch follows until C2, and no vector run repaid within
  50 000 batches except one. No explicit Vector API code outside kernels with a decision record.
- **K4 cold path: fails.** A compiled region repays its generation and compile cost after
  20 000–48 000 batches of 2 048 rows (about 40–100 million rows), not 256. Before C2, the
  generated scalar code runs about 10× slower per batch than the warm interpreter, for about
  350–530 batches (Vector API code 90–250× slower). Change 107
  compiles only regions of queries that already ran longer than the measured break-even.
- **K5 backend: fails as measured; Janino stays.** The ClassFile API compiles 19–23× faster than
  Janino in a warm JVM (0.2–0.8 ms against 5–17 ms) and unloads more cleanly (2 000 of 2 000
  classes, metaspace back to 2.2 MB against 5.6 MB), but its run time is 10–33 % worse on nullable,
  conjunction, and class B cells (facts). The loss is most likely in how the spike's bytecode emitter
  combines validity, not in the API; the criterion is re-run when change 105 has an emitter worth
  comparing.
- **K6 kernel form: inlining holds, speed fails narrowly.** C2 inlined every hot kernel and memory
  accessor call (730 `inline (hot)` decisions, no C2 refusal). Hand-inlined code is slower in the
  interpreter (3–5 %) but faster in two fused cells: `DEC64` depth 4 by 5.1 % and timestamp depth 4
  by 7.4 % (facts). As written, change 105 emits kernel bodies inline; since the per-value method
  is inlined and the difference is within 7.4 % either way, the maintainer may accept the method
  form instead.
- **K7 adaptivity: fails.** Over the 40 sweep cells, the best fixed variant (vector blocks where
  available) is within 1.2× of the per-cell best on 32 cells; the per-cell best wins by ≥ 1.2× on
  8 (20 %, criterion 25 %). The simplest rule ("vector blocks when at least 25 % of rows are
  selected, scalar fused otherwise, never the interpreter") keeps 99 % of the per-cell-best gain,
  but on batches whose density changes the chooser is 23–50 % slower than the better pure form at
  each density measured alone (vector blocks alone lose 14–43 % when densities are mixed). Change
  107 tiers by run length only, and change 105 emits one flavor.

**Crossover map.** The interpreter never wins a steady-state cell: fused scalar beats it on every
sweep cell, by 1.0–3.0×. Vector blocks win on ALL and dense BITMASK selections (crossover between
10 % and 50 % selected rows), lose on sparse BITMASK, and do not apply to INDEXED selections, 64-bit
multiplication, rescaling, `DEC128`, or `CASE`. Memory-bound shapes shrink every gain; the hash probe
in main memory reverses it. On the cold path the warm interpreter wins every query shorter than
about 10 000–40 000 batches.

**Bytecode backend for change 105:** Janino (K5), with the ClassFile API re-measured once its emitter
handles validity like the Java source.

**Vector API policy:** none in query-specific generated code; only in kernels with a decision record
(K3), and then only where the batch's selected fraction is known to be dense.

**Tiering policy for change 107:** do not compile a region before it has processed at least 10 000
batches; by the replay, compiling at that point costs at most the compile time on queries that end
soon after, and saves 1–16 % on queries of about 50 000 batches or more. Per-query compilation does
not help short queries at all (K4).

**Kernel definition form:** per-value static methods on primitives, inlined by C2 (K6 inlining
holds); see K6 for the narrow speed result.

**Spike limitations to keep in mind:** the interpreter and the scalar fused loops write validity one
row at a time, which overstates fusion and SIMD on null-bearing cells; `-XX:-UseSuperWord` showed
that C2's auto-vectorization is unstable here (in two cells it made an interpreter loop about 2×
slower, and two forks of one cell differed 3×); the grid is a curated 54 + 40 cells, not the full
cross product.

### Tables

Generated from the raw outputs by the session's analysis; `fact`/`noisy` per D3.

#### Change 103 baseline (native, D10)

##### Temporal `small` (1M transfers)

| Query | Threads | Status | Rows | Cold total ms | Warm median ms | Warm p95 ms | Spread | Label |
|---|---|---|---|---|---|---|---|---|
| a01_window_sum_1pct | 1 | ok | 2641 | 90.3 | 28.23 | 29.02 | 2.8% | fact |
| a01_window_sum_1pct_ctl | 1 | ok | 60905 | 386.1 | 335.67 | 339.38 | 1.1% | fact |
| a02_window_count_10pct | 1 | ok | 1 | 88.4 | 31.07 | 31.61 | 1.8% | fact |
| a02_window_count_10pct_ctl | 1 | ok | 1 | 70.0 | 24.29 | 24.66 | 1.5% | fact |
| a03_window_sum_50pct | 1 | ok | 5 | 381.3 | 322.07 | 324.31 | 0.7% | fact |
| a03_window_sum_50pct_ctl | 1 | ok | 5 | 598.0 | 548.66 | 551.36 | 0.5% | fact |
| a04_structuring_daily | 1 | ok | 232 | 208.2 | 149.49 | 151.66 | 1.4% | fact |
| a04_structuring_daily_ctl | 1 | ok | 232 | 188.5 | 129.04 | 131.03 | 1.5% | fact |
| a05_velocity_7d | 1 | ok | 1 | 89.5 | 36.26 | 38.00 | 4.8% | fact |
| a05_velocity_7d_ctl | 1 | ok | 1 | 70.2 | 24.12 | 24.55 | 1.8% | fact |
| a06_risk_score_case | 1 | ok | 691 | 312.7 | 240.51 | 243.17 | 1.1% | fact |
| a06_risk_score_case_ctl | 1 | ok | 3290 | 297.4 | 235.12 | 239.80 | 2.0% | fact |
| b01_relay_pair | 1 | ok | 1 | 427.0 | 358.23 | 362.84 | 1.3% | fact |
| b01_relay_pair_ctl | 1 | ok | 1 | 392.9 | 271.62 | 339.06 | 24.8% | noisy |
| b02_fan_in_window | 1 | ok | 1 | 1,688.9 | 1,581.27 | 1,598.57 | 1.1% | fact |
| b02_fan_in_window_ctl | 1 | ok | 1 | 5,343.3 | 5,132.29 | 5,182.79 | 1.0% | fact |
| c01_paths_k2_exists | 1 | ok | 1 | 7,838.1 | 7,721.90 | 7,785.28 | 0.8% | fact |
| c01_paths_k2_exists_ctl | 1 | ok | 1 | 3,687.4 | 3,629.03 | 3,665.57 | 1.0% | fact |
| c02_paths_k2_count | 1 | ok | 1 | 7,902.9 | 7,766.89 | 7,812.08 | 0.6% | fact |
| c02_paths_k2_count_ctl | 1 | ok | 1 | 3,659.9 | 3,615.38 | 3,628.11 | 0.4% | fact |
| c03_paths_k2_endpoints | 1 | ok | 41 | 243.8 | 137.45 | 140.34 | 2.1% | fact |
| c03_paths_k2_endpoints_ctl | 1 | ok | 6889 | 104.2 | 49.21 | 50.08 | 1.8% | fact |
| c04_paths_k3_exists | 1 | ok | 1 | 16,906.7 | 16,699.65 | 16,824.77 | 0.7% | fact |
| c04_paths_k3_exists_ctl | 1 | ok | 1 | 5,721.9 | 5,644.40 | 5,669.73 | 0.4% | fact |
| c05_paths_k3_count | 1 | ok | 1 | 16,905.8 | 16,687.11 | 16,866.30 | 1.1% | fact |
| c05_paths_k3_count_ctl | 1 | ok | 1 | 5,600.4 | 5,552.09 | 5,591.79 | 0.7% | fact |
| c06_paths_k3_endpoints | 1 | ok | 44 | 362.7 | 252.68 | 255.33 | 1.0% | fact |
| c06_paths_k3_endpoints_ctl | 1 | ok | 21381 | 131.4 | 75.47 | 76.46 | 1.3% | fact |
| c07_paths_k4_exists | 1 | ok | 1 | 38,352.2 | 38,250.40 | 38,315.21 | 0.2% | fact |
| c07_paths_k4_exists_ctl | 1 | ok | 1 | 9,381.0 | 9,490.35 | 9,587.08 | 1.0% | fact |
| c08_paths_k4_count | 1 | ok | 1 | 38,509.4 | 37,599.92 | 38,001.98 | 1.1% | fact |
| c08_paths_k4_count_ctl | 1 | ok | 1 | 9,198.0 | 9,023.09 | 9,066.13 | 0.5% | fact |
| c09_paths_k4_endpoints | 1 | ok | 44 | 633.3 | 508.16 | 513.26 | 1.0% | fact |
| c09_paths_k4_endpoints_ctl | 1 | ok | 54477 | 192.0 | 134.71 | 136.17 | 1.1% | fact |
| a01_window_sum_1pct | 4 | ok | 2641 | 69.0 | 11.69 | 13.20 | 12.9% | noisy |
| a01_window_sum_1pct_ctl | 4 | ok | 60905 | 149.4 | 94.53 | 95.76 | 1.3% | fact |
| a02_window_count_10pct | 4 | ok | 1 | 68.3 | 11.96 | 13.76 | 15.0% | noisy |
| a02_window_count_10pct_ctl | 4 | ok | 1 | 57.7 | 11.18 | 12.09 | 8.2% | noisy |
| a03_window_sum_50pct | 4 | ok | 5 | 146.7 | 89.41 | 91.60 | 2.4% | fact |
| a03_window_sum_50pct_ctl | 4 | ok | 5 | 197.5 | 146.14 | 148.18 | 1.4% | fact |
| a04_structuring_daily | 4 | ok | 232 | 101.5 | 46.94 | 48.40 | 3.1% | fact |
| a04_structuring_daily_ctl | 4 | ok | 232 | 93.9 | 40.60 | 45.41 | 11.9% | noisy |
| a05_velocity_7d | 4 | ok | 1 | 66.9 | 11.41 | 13.75 | 20.6% | noisy |
| a05_velocity_7d_ctl | 4 | ok | 1 | 57.5 | 11.25 | 12.09 | 7.4% | noisy |
| a06_risk_score_case | 4 | ok | 691 | 134.6 | 67.06 | 80.32 | 19.8% | noisy |
| a06_risk_score_case_ctl | 4 | ok | 3290 | 124.2 | 64.18 | 65.12 | 1.5% | fact |
| b01_relay_pair | 4 | ok | 1 | 155.1 | 99.40 | 106.66 | 7.3% | noisy |
| b01_relay_pair_ctl | 4 | ok | 1 | 124.6 | 73.50 | 116.49 | 58.5% | noisy |
| b02_fan_in_window | 4 | ok | 1 | 629.2 | 555.21 | 570.59 | 2.8% | fact |
| b02_fan_in_window_ctl | 4 | ok | 1 | 1,526.1 | 1,423.44 | 1,451.80 | 2.0% | fact |
| c01_paths_k2_exists | 4 | ok | 1 | 6,176.2 | 5,990.55 | 6,038.49 | 0.8% | fact |
| c01_paths_k2_exists_ctl | 4 | ok | 1 | 3,655.1 | 3,580.60 | 3,602.50 | 0.6% | fact |
| c02_paths_k2_count | 4 | ok | 1 | 6,079.9 | 5,939.51 | 5,986.26 | 0.8% | fact |
| c02_paths_k2_count_ctl | 4 | ok | 1 | 3,621.6 | 3,567.14 | 3,585.25 | 0.5% | fact |
| c03_paths_k2_endpoints | 4 | ok | 41 | 188.5 | 90.08 | 93.23 | 3.5% | fact |
| c03_paths_k2_endpoints_ctl | 4 | ok | 6889 | 101.1 | 47.66 | 48.77 | 2.3% | fact |
| c04_paths_k3_exists | 4 | ok | 1 | 10,118.5 | 9,680.93 | 10,241.16 | 5.8% | noisy |
| c04_paths_k3_exists_ctl | 4 | ok | 1 | 5,374.2 | 5,227.83 | 5,274.80 | 0.9% | fact |
| c05_paths_k3_count | 4 | ok | 1 | 10,238.4 | 9,917.17 | 10,221.67 | 3.1% | fact |
| c05_paths_k3_count_ctl | 4 | ok | 1 | 5,263.8 | 5,225.33 | 5,263.52 | 0.7% | fact |
| c06_paths_k3_endpoints | 4 | ok | 44 | 246.3 | 143.56 | 149.66 | 4.3% | fact |
| c06_paths_k3_endpoints_ctl | 4 | ok | 21381 | 122.7 | 68.39 | 70.89 | 3.7% | fact |
| c07_paths_k4_exists | 4 | ok | 1 | 18,463.0 | 18,007.69 | 18,266.84 | 1.4% | fact |
| c07_paths_k4_exists_ctl | 4 | ok | 1 | 7,915.7 | 7,809.86 | 7,870.60 | 0.8% | fact |
| c08_paths_k4_count | 4 | ok | 1 | 18,454.5 | 18,111.19 | 18,344.89 | 1.3% | fact |
| c08_paths_k4_count_ctl | 4 | ok | 1 | 7,772.1 | 7,733.17 | 7,901.01 | 2.2% | fact |
| c09_paths_k4_endpoints | 4 | ok | 44 | 358.6 | 251.37 | 258.92 | 3.0% | fact |
| c09_paths_k4_endpoints_ctl | 4 | ok | 54477 | 161.0 | 105.23 | 107.70 | 2.4% | fact |

##### Temporal `medium`, classes A and B

| Query | Threads | Status | Rows | Cold total ms | Warm median ms | Warm p95 ms | Spread | Label |
|---|---|---|---|---|---|---|---|---|
| a01_window_sum_1pct | 1 | ok | 19753 | 384.8 | 252.70 | 258.65 | 2.4% | fact |
| a01_window_sum_1pct_ctl | 1 | ok | 508809 | 3,086.6 | 2,989.77 | 3,001.55 | 0.4% | fact |
| a02_window_count_10pct | 1 | ok | 1 | 419.7 | 306.46 | 308.77 | 0.8% | fact |
| a02_window_count_10pct_ctl | 1 | ok | 1 | 265.5 | 200.08 | 201.78 | 0.9% | fact |
| a03_window_sum_50pct | 1 | ok | 5 | 3,077.4 | 2,963.69 | 2,969.07 | 0.2% | fact |
| a03_window_sum_50pct_ctl | 1 | ok | 5 | 5,068.6 | 4,977.56 | 4,983.65 | 0.1% | fact |
| a04_structuring_daily | 1 | ok | 15018 | 1,536.9 | 1,417.04 | 1,429.31 | 0.9% | fact |
| a04_structuring_daily_ctl | 1 | ok | 15018 | 1,336.3 | 1,204.85 | 1,225.51 | 1.7% | fact |
| a05_velocity_7d | 1 | ok | 1 | 405.2 | 312.30 | 313.26 | 0.3% | fact |
| a05_velocity_7d_ctl | 1 | ok | 1 | 264.3 | 199.95 | 201.60 | 0.8% | fact |
| a06_risk_score_case | 1 | ok | 4923 | 2,504.3 | 2,319.01 | 2,329.89 | 0.5% | fact |
| a06_risk_score_case_ctl | 1 | ok | 23047 | 2,147.2 | 2,054.57 | 2,079.24 | 1.2% | fact |
| b01_relay_pair | 1 | ok | 1 | 3,419.9 | 3,269.68 | 3,284.73 | 0.5% | fact |
| b01_relay_pair_ctl | 1 | ok | 1 | 2,592.5 | 2,552.09 | 2,573.28 | 0.8% | fact |
| b02_fan_in_window | 1 | ok | 1 | 16,848.1 | 16,350.44 | 16,553.12 | 1.2% | fact |
| b02_fan_in_window_ctl | 1 | ok | 1 | 50,843.6 | 49,535.47 | 49,995.07 | 0.9% | fact |
| a01_window_sum_1pct | 4 | ok | 19753 | 165.2 | 75.84 | 87.87 | 15.9% | noisy |
| a01_window_sum_1pct_ctl | 4 | ok | 508809 | 926.4 | 843.29 | 856.62 | 1.6% | fact |
| a02_window_count_10pct | 4 | ok | 1 | 169.0 | 98.03 | 115.62 | 17.9% | noisy |
| a02_window_count_10pct_ctl | 4 | ok | 1 | 135.8 | 79.29 | 93.68 | 18.2% | noisy |
| a03_window_sum_50pct | 4 | ok | 5 | 872.4 | 801.33 | 815.82 | 1.8% | fact |
| a03_window_sum_50pct_ctl | 4 | ok | 5 | 1,416.2 | 1,350.85 | 1,355.06 | 0.3% | fact |
| a04_structuring_daily | 4 | ok | 15018 | 510.5 | 431.76 | 445.16 | 3.1% | fact |
| a04_structuring_daily_ctl | 4 | ok | 15018 | 418.4 | 344.60 | 362.32 | 5.1% | noisy |
| a05_velocity_7d | 4 | ok | 1 | 157.6 | 86.43 | 98.42 | 13.9% | noisy |
| a05_velocity_7d_ctl | 4 | ok | 1 | 137.6 | 84.90 | 96.11 | 13.2% | noisy |
| a06_risk_score_case | 4 | ok | 4923 | 765.6 | 657.36 | 687.34 | 4.6% | fact |
| a06_risk_score_case_ctl | 4 | ok | 23047 | 630.0 | 547.45 | 557.43 | 1.8% | fact |
| b01_relay_pair | 4 | ok | 1 | 969.5 | 880.34 | 885.48 | 0.6% | fact |
| b01_relay_pair_ctl | 4 | ok | 1 | 740.4 | 667.77 | 689.24 | 3.2% | fact |
| b02_fan_in_window | 4 | ok | 1 | 6,001.5 | 5,913.53 | 5,949.05 | 0.6% | fact |
| b02_fan_in_window_ctl | 4 | ok | 1 | 15,589.4 | 15,101.68 | 15,191.61 | 0.6% | fact |

##### Temporal `large`, classes A and B

| Query | Threads | Status | Rows | Cold total ms | Warm median ms | Warm p95 ms | Spread | Label |
|---|---|---|---|---|---|---|---|---|
| a01_window_sum_1pct | 1 | ok | 151030 | 3,436.8 | 2,574.22 | 2,601.21 | 1.0% | fact |
| a01_window_sum_1pct_ctl | 1 | ok | 4270619 | 30,010.5 | 29,456.13 | 29,526.49 | 0.2% | fact |
| a02_window_count_10pct | 1 | ok | 1 | 3,855.3 | 3,149.87 | 3,176.53 | 0.8% | fact |
| a02_window_count_10pct_ctl | 1 | ok | 1 | 2,105.3 | 1,859.20 | 1,877.50 | 1.0% | fact |
| a03_window_sum_50pct | 1 | ok | 5 | 30,296.5 | 29,924.81 | 30,213.71 | 1.0% | fact |
| a03_window_sum_50pct_ctl | 1 | ok | 5 | 50,609.9 | 50,058.44 | 50,231.50 | 0.3% | fact |
| a04_structuring_daily | 1 | ok | 120459 | 14,459.6 | 13,838.22 | 13,970.81 | 1.0% | fact |
| a04_structuring_daily_ctl | 1 | ok | 120459 | 13,464.3 | 12,619.44 | 12,661.47 | 0.3% | fact |
| a05_velocity_7d | 1 | ok | 1 | 3,513.1 | 3,019.80 | 3,029.52 | 0.3% | fact |
| a05_velocity_7d_ctl | 1 | ok | 1 | 2,099.0 | 1,860.55 | 1,893.38 | 1.8% | fact |
| a06_risk_score_case | 1 | ok | 36363 | 26,874.6 | 26,498.74 | 26,760.02 | 1.0% | fact |
| a06_risk_score_case_ctl | 1 | ok | 170976 | 23,000.0 | 22,574.53 | 23,085.34 | 2.3% | fact |
| b01_relay_pair | 1 | ok | 1 | 35,968.4 | 34,843.29 | 35,070.59 | 0.7% | fact |
| b01_relay_pair_ctl | 1 | ok | 1 | 27,915.2 | 27,654.13 | 27,838.27 | 0.7% | fact |
| b02_fan_in_window | 1 | timeout | None | 204,272.3 | — | — | — | — |
| b02_fan_in_window_ctl | 1 | failed | None |  | — | — | — | — |
| a01_window_sum_1pct | 4 | ok | 151030 | 1,081.0 | 721.21 | 799.18 | 10.8% | noisy |
| a01_window_sum_1pct_ctl | 4 | ok | 4270619 | 8,556.8 | 8,296.55 | 8,745.59 | 5.4% | noisy |
| a02_window_count_10pct | 4 | ok | 1 | 1,198.0 | 913.86 | 1,036.92 | 13.5% | noisy |
| a02_window_count_10pct_ctl | 4 | ok | 1 | 834.0 | 650.61 | 681.03 | 4.7% | fact |
| a03_window_sum_50pct | 4 | ok | 5 | 8,183.2 | 7,866.60 | 7,942.14 | 1.0% | fact |
| a03_window_sum_50pct_ctl | 4 | ok | 5 | 13,588.5 | 13,355.33 | 13,359.82 | 0.0% | fact |
| a04_structuring_daily | 4 | ok | 120459 | 4,147.6 | 3,814.71 | 3,961.50 | 3.8% | fact |
| a04_structuring_daily_ctl | 4 | ok | 120459 | 3,871.3 | 3,504.33 | 3,639.85 | 3.9% | fact |
| a05_velocity_7d | 4 | ok | 1 | 1,105.4 | 821.21 | 845.98 | 3.0% | fact |
| a05_velocity_7d_ctl | 4 | ok | 1 | 843.8 | 643.10 | 662.96 | 3.1% | fact |
| a06_risk_score_case | 4 | ok | 36363 | 7,645.0 | 7,097.00 | 7,333.01 | 3.3% | fact |
| a06_risk_score_case_ctl | 4 | ok | 170976 | 5,578.2 | 5,282.31 | 5,320.36 | 0.7% | fact |
| b01_relay_pair | 4 | ok | 1 | 8,470.1 | 8,010.37 | 8,110.53 | 1.3% | fact |
| b01_relay_pair_ctl | 4 | ok | 1 | 6,506.8 | 6,230.31 | 6,327.15 | 1.6% | fact |
| b02_fan_in_window | 4 | ok | 1 | 65,274.0 | 66,323.93 | 67,219.47 | 1.4% | fact |
| b02_fan_in_window_ctl | 4 | failed | None |  | — | — | — | — |

##### LDBC SF0.1 regression queries

| Query | Threads | Status | Rows | Cold total ms | Warm median ms | Warm p95 ms | Spread | Label |
|---|---|---|---|---|---|---|---|---|
| q01 | 1 | ok | 0 | 53.9 | 0.06 | 0.08 | 25.5% | noisy |
| q02 | 1 | ok | 0 | 54.0 | 0.08 | 0.09 | 21.7% | noisy |
| q03 | 1 | ok | 0 | 50.0 | 0.01 | 0.01 | 6.1% | noisy |
| q04 | 1 | ok | 0 | 54.2 | 0.04 | 0.04 | 15.3% | noisy |
| q05 | 1 | ok | 0 | 56.2 | 0.85 | 0.87 | 2.5% | fact |
| q06 | 1 | ok | 0 | 52.8 | 0.38 | 0.41 | 6.7% | noisy |
| q07 | 1 | ok | 0 | 64.5 | 0.12 | 0.15 | 18.1% | noisy |
| q08 | 1 | ok | 1 | 56.2 | 0.18 | 0.20 | 11.4% | noisy |
| q09 | 1 | ok | 0 | 55.0 | 0.05 | 0.05 | 10.5% | noisy |
| q10 | 1 | ok | 0 | 55.4 | 0.08 | 0.10 | 22.3% | noisy |
| q11 | 1 | ok | 1 | 59.6 | 1.92 | 1.98 | 3.3% | fact |
| q12 | 1 | ok | 1 | 60.2 | 1.24 | 1.28 | 3.4% | fact |
| q13 | 1 | ok | 1 | 57.6 | 0.08 | 0.10 | 19.5% | noisy |
| q14 | 1 | ok | 1 | 55.0 | 0.08 | 0.10 | 30.5% | noisy |
| q15 | 1 | ok | 1 | 56.2 | 0.44 | 0.46 | 5.8% | noisy |
| q16 | 1 | ok | 1 | 57.2 | 0.06 | 0.07 | 20.9% | noisy |
| q17 | 1 | ok | 1 | 56.7 | 0.86 | 0.88 | 2.2% | fact |
| q18 | 1 | ok | 1 | 57.4 | 0.52 | 0.55 | 5.5% | noisy |
| q19 | 1 | ok | 1 | 60.3 | 1.23 | 1.26 | 2.0% | fact |
| q20 | 1 | ok | 1 | 53.7 | 0.26 | 0.28 | 6.2% | noisy |
| q21 | 1 | ok | 1 | 56.0 | 0.05 | 0.05 | 9.3% | noisy |
| q22 | 1 | ok | 1 | 60.9 | 0.51 | 0.54 | 4.6% | fact |
| q23 | 1 | ok | 1 | 58.3 | 0.12 | 0.14 | 21.0% | noisy |
| q24 | 1 | ok | 1 | 58.0 | 0.11 | 0.13 | 17.1% | noisy |
| q25 | 1 | ok | 1 | 56.9 | 0.11 | 0.14 | 25.0% | noisy |
| q26 | 1 | ok | 1 | 57.6 | 0.13 | 0.16 | 22.8% | noisy |
| q27 | 1 | ok | 1 | 63.3 | 0.22 | 0.24 | 10.6% | noisy |
| q28 | 1 | ok | 1 | 59.9 | 0.16 | 0.19 | 18.3% | noisy |
| q29 | 1 | ok | 1 | 56.9 | 0.06 | 0.07 | 28.4% | noisy |
| q30 | 1 | ok | 1 | 82.2 | 19.92 | 20.32 | 2.0% | fact |
| q01 | 4 | ok | 0 | 53.3 | 0.06 | 0.07 | 18.2% | noisy |
| q02 | 4 | ok | 0 | 55.8 | 0.75 | 1.47 | 97.2% | noisy |
| q03 | 4 | ok | 0 | 52.3 | 0.01 | 0.02 | 12.2% | noisy |
| q04 | 4 | ok | 0 | 55.9 | 0.19 | 1.18 | 507.9% | noisy |
| q05 | 4 | ok | 0 | 59.1 | 3.57 | 4.66 | 30.6% | noisy |
| q06 | 4 | ok | 0 | 55.9 | 1.53 | 2.32 | 51.4% | noisy |
| q07 | 4 | ok | 0 | 67.3 | 1.77 | 2.85 | 61.5% | noisy |
| q08 | 4 | ok | 1 | 60.3 | 2.83 | 4.40 | 55.5% | noisy |
| q09 | 4 | ok | 0 | 55.9 | 0.05 | 0.07 | 32.2% | noisy |
| q10 | 4 | ok | 0 | 59.7 | 0.56 | 2.94 | 429.0% | noisy |
| q11 | 4 | ok | 1 | 62.0 | 3.46 | 4.43 | 28.2% | noisy |
| q12 | 4 | ok | 1 | 64.6 | 3.44 | 4.47 | 30.0% | noisy |
| q13 | 4 | ok | 1 | 60.4 | 0.47 | 1.87 | 297.4% | noisy |
| q14 | 4 | ok | 1 | 58.0 | 1.52 | 3.06 | 101.9% | noisy |
| q15 | 4 | ok | 1 | 60.2 | 1.94 | 3.12 | 60.4% | noisy |
| q16 | 4 | ok | 1 | 60.4 | 0.35 | 0.41 | 18.7% | noisy |
| q17 | 4 | ok | 1 | 61.6 | 2.48 | 3.90 | 57.2% | noisy |
| q18 | 4 | ok | 1 | 61.1 | 2.70 | 4.17 | 54.1% | noisy |
| q19 | 4 | ok | 1 | 64.6 | 2.71 | 4.10 | 51.7% | noisy |
| q20 | 4 | ok | 1 | 55.7 | 0.50 | 0.55 | 9.3% | noisy |
| q21 | 4 | ok | 1 | 58.0 | 0.41 | 1.30 | 220.6% | noisy |
| q22 | 4 | ok | 1 | 65.1 | 1.88 | 2.78 | 47.6% | noisy |
| q23 | 4 | ok | 1 | 61.8 | 1.80 | 2.99 | 66.0% | noisy |
| q24 | 4 | ok | 1 | 60.4 | 1.91 | 2.81 | 47.4% | noisy |
| q25 | 4 | ok | 1 | 61.0 | 2.68 | 4.21 | 57.2% | noisy |
| q26 | 4 | ok | 1 | 60.1 | 0.75 | 2.72 | 261.8% | noisy |
| q27 | 4 | ok | 1 | 64.6 | 1.95 | 2.82 | 45.1% | noisy |
| q28 | 4 | ok | 1 | 63.8 | 1.14 | 2.88 | 153.1% | noisy |
| q29 | 4 | ok | 1 | 62.1 | 0.34 | 0.50 | 47.0% | noisy |
| q30 | 4 | ok | 1 | 75.5 | 15.64 | 16.99 | 8.6% | noisy |

##### Class C at `small`: time against the length bound

| Length | Form | Time-respecting ms (1 / 4 threads) | Control ms (1 / 4 threads) | Valid paths (count form) | Endpoint pairs, respecting / control |
|---|---|---|---|---|---|
| 2 | exists | 7,722 / 5,991 | 3,629 / 3,581 |  |  |
| 2 | count | 7,767 / 5,940 | 3,615 / 3,567 | 3872 |  |
| 2 | endpoints | 137 / 90 | 49 / 48 |  | 41 / 6889 |
| 3 | exists | 16,700 / 9,681 | 5,644 / 5,228 |  |  |
| 3 | count | 16,687 / 9,917 | 5,552 / 5,225 | 4047 |  |
| 3 | endpoints | 253 / 144 | 75 / 68 |  | 44 / 21381 |
| 4 | exists | 38,250 / 18,008 | 9,490 / 7,810 |  |  |
| 4 | count | 37,600 / 18,111 | 9,023 / 7,733 | 4085 |  |
| 4 | endpoints | 508 / 251 | 135 / 105 |  | 44 / 54477 |

##### Scaling, 1 thread, classes A and B (warm median ms)

| Query | small | medium | large | medium/small | large/medium |
|---|---|---|---|---|---|
| a01_window_sum_1pct | 28.2 | 252.7 | 2,574 | 9.0× | 10.2× |
| a01_window_sum_1pct_ctl | 335.7 | 2,989.8 | 29,456 | 8.9× | 9.9× |
| a02_window_count_10pct | 31.1 | 306.5 | 3,150 | 9.9× | 10.3× |
| a02_window_count_10pct_ctl | 24.3 | 200.1 | 1,859 | 8.2× | 9.3× |
| a03_window_sum_50pct | 322.1 | 2,963.7 | 29,925 | 9.2× | 10.1× |
| a03_window_sum_50pct_ctl | 548.7 | 4,977.6 | 50,058 | 9.1× | 10.1× |
| a04_structuring_daily | 149.5 | 1,417.0 | 13,838 | 9.5× | 9.8× |
| a04_structuring_daily_ctl | 129.0 | 1,204.9 | 12,619 | 9.3× | 10.5× |
| a05_velocity_7d | 36.3 | 312.3 | 3,020 | 8.6× | 9.7× |
| a05_velocity_7d_ctl | 24.1 | 199.9 | 1,861 | 8.3× | 9.3× |
| a06_risk_score_case | 240.5 | 2,319.0 | 26,499 | 9.6× | 11.4× |
| a06_risk_score_case_ctl | 235.1 | 2,054.6 | 22,575 | 8.7× | 11.0× |
| b01_relay_pair | 358.2 | 3,269.7 | 34,843 | 9.1× | 10.7× |
| b01_relay_pair_ctl | 271.6 | 2,552.1 | 27,654 | 9.4× | 10.8× |
| b02_fan_in_window | 1,581.3 | 16,350.4 | timeout | 10.3× | — |
| b02_fan_in_window_ctl | 5,132.3 | 49,535.5 | failed | 9.7× | — |

##### Ladybug4j snapshot against native (D7)

| Workers | Mode | Status | Geo-mean Ladybug4j/native | Min | Max | Facts (both sides) |
|---|---|---|---|---|---|---|
| 1 | interpreted | {'ok': 30} | 19.7× | 3.3× | 98.4× | 0/30 |
| 1 | eager | {'ok': 30} | 20.1× | 2.9× | 162.2× | 0/30 |
| 1 | tiered | {'ok': 30} | 18.3× | 2.7× | 158.2× | 0/30 |
| 4 | interpreted | {'ok': 30} | 6.8× | 1.8× | 115.0× | 0/30 |
| 4 | eager | {'ok': 30} | 6.0× | 1.3× | 116.4× | 0/30 |
| 4 | tiered | {'ok': 30} | 5.9× | 1.5× | 113.6× | 0/30 |

| Query | native ms (1 w) | interpreted (1 w) | tiered (1 w) | native ms (4 w) | interpreted (4 w) | tiered (4 w) |
|---|---|---|---|---|---|---|
| q01 | 0.06* | 3.13* | 6.77* | 0.06* | 6.07* | 4.51* |
| q02 | 0.08* | 2.48* | 2.40* | 0.75* | 6.62* | 5.49* |
| q03 | 0.01* | 0.57* | 0.61* | 0.01* | 0.93* | 0.79* |
| q04 | 0.04* | 1.01* | 0.78* | 0.19* | 3.30* | 2.25* |
| q05 | 0.85 | 6.58* | 3.72* | 3.57* | 6.54* | 5.84* |
| q06 | 0.38* | 4.27* | 2.18* | 1.53* | 4.06* | 3.59* |
| q07 | 0.12* | 5.18* | 4.19* | 1.77* | 8.01* | 7.28* |
| q08 | 0.18* | 6.49* | 3.35* | 2.83* | 7.74* | 7.07* |
| q09 | 0.05* | 3.89* | 2.23* | 0.05* | 6.00* | 5.93* |
| q10 | 0.08* | 2.75* | 2.26* | 0.56* | 4.77* | 4.29* |
| q11 | 1.92 | 7.60* | 9.65* | 3.46* | 22.56* | 23.58* |
| q12 | 1.24 | 5.01* | 7.83* | 3.44* | 15.52* | 12.75* |
| q13 | 0.08* | 2.31* | 1.38* | 0.47* | 3.19* | 2.74* |
| q14 | 0.08* | 1.45* | 1.27* | 1.52* | 3.73* | 3.43* |
| q15 | 0.44* | 3.39* | 2.75* | 1.94* | 4.77* | 4.04* |
| q16 | 0.06* | 1.02* | 1.16* | 0.35* | 3.86* | 3.36* |
| q17 | 0.86 | 71.74* | 32.83* | 2.48* | 38.32* | 40.37* |
| q18 | 0.52* | 4.80* | 5.90* | 2.70* | 9.23* | 8.43* |
| q19 | 1.23 | 6.34* | 15.15* | 2.71* | 12.23* | 10.69* |
| q20 | 0.26* | 25.95* | 41.75* | 0.50* | 10.24* | 9.64* |
| q21 | 0.05* | 0.95* | 1.12* | 0.41* | 3.67* | 1.98* |
| q22 | 0.51 | 1.68* | 1.39* | 1.88* | 3.75* | 3.64* |
| q23 | 0.12* | 7.29* | 7.06* | 1.80* | 7.55* | 7.32* |
| q24 | 0.11* | 3.68* | 3.47* | 1.91* | 5.14* | 5.01* |
| q25 | 0.11* | 1.36* | 1.31* | 2.68* | 5.01* | 4.00* |
| q26 | 0.13* | 4.65* | 4.12* | 0.75* | 4.55* | 3.73* |
| q27 | 0.22* | 7.10* | 5.91* | 1.95* | 5.52* | 4.44* |
| q28 | 0.16* | 1.70* | 1.53* | 1.14* | 4.79* | 4.29* |
| q29 | 0.06* | 1.20* | 1.08* | 0.34* | 3.82* | 2.71* |
| q30 | 19.92 | 101.22* | 105.33* | 15.64* | 118.94* | 120.59* |

`*` marks a noisy number (spread above 5 %).

Temporal `small` coverage (interpreted, 1 worker): ok: 2, unsupported LBJ-function-unsupported-builtin: 1, unsupported LBJ-parser-unsupported-clauses: 5, unsupported LBJ-parser-unsupported-expressions: 8, unsupported LBJ-parser-unsupported-patterns: 18.

##### Spike: grid (ns per batch of 2 048 rows, ± score error; `*` noisy)

| Cell | Interpreter | Fused | Fused + Vector API | ClassFile |
|---|---|---|---|---|
| arith:INT64:d1:s100:n0:all:cache:e0 | 2,477 ±1% | 1,585 ±54%* | 769 ±1% | 1,208 ±1% |
| arith:INT64:d4:s100:n0:all:cache:e0 | 4,862 ±1% | 3,462 ±1% | — | 3,471 ±0% |
| arith:INT64:d16:s100:n0:all:cache:e0 | 20,384 ±5% | 14,082 ±1% | — | 14,047 ±1% |
| arith:DOUBLE:d1:s100:n0:all:cache:e0 | 749 ±1% | 731 ±1% | 638 ±2% | 713 ±1% |
| arith:DOUBLE:d4:s100:n0:all:cache:e0 | 2,873 ±1% | 1,303 ±1% | 1,154 ±7%* | 1,313 ±1% |
| arith:DOUBLE:d16:s100:n0:all:cache:e0 | 11,324 ±1% | 5,733 ±1% | 2,915 ±1% | 5,718 ±1% |
| arith:DEC64:d1:s100:n0:all:cache:e0 | 1,281 ±0% | 1,206 ±1% | 814 ±4% | 1,206 ±1% |
| arith:DEC64:d4:s100:n0:all:cache:e0 | 7,498 ±1% | 5,323 ±1% | — | 5,409 ±2% |
| arith:DEC64:d16:s100:n0:all:cache:e0 | 37,299 ±8%* | 30,656 ±2% | — | 30,708 ±2% |
| arith:DEC128:d1:s100:n0:all:cache:e0 | 2,531 ±1% | 2,526 ±1% | — | 2,526 ±1% |
| arith:DEC128:d4:s100:n0:all:cache:e0 | 10,334 ±1% | 7,921 ±1% | — | 7,956 ±1% |
| arith:DEC128:d16:s100:n0:all:cache:e0 | 41,791 ±2% | 105,805 ±1% | — | 105,335 ±2% |
| arith:TIMESTAMP:d1:s100:n0:all:cache:e0 | 1,278 ±1% | 1,205 ±1% | 807 ±5% | 1,203 ±1% |
| arith:TIMESTAMP:d4:s100:n0:all:cache:e0 | 10,724 ±83%* | 4,835 ±11%* | 1,525 ±4% | 4,585 ±1% |
| arith:TIMESTAMP:d16:s100:n0:all:cache:e0 | 21,086 ±4% | 13,889 ±1% | 4,593 ±1% | 13,859 ±1% |
| filter:INT64:d4:s0.1:n0:all:cache:e0 | 5,349 ±1% | 3,588 ±0% | — | 3,459 ±1% |
| filter:INT64:d4:s1:n0:all:cache:e0 | 5,244 ±4% | 3,812 ±1% | — | 3,765 ±1% |
| filter:INT64:d4:s10:n0:all:cache:e0 | 5,451 ±1% | 3,618 ±1% | — | 3,705 ±2% |
| filter:INT64:d4:s50:n0:all:cache:e0 | 6,617 ±1% | 4,008 ±1% | — | 3,999 ±1% |
| filter:INT64:d4:s100:n0:all:cache:e0 | 5,479 ±2% | 3,804 ±1% | — | 3,799 ±1% |
| filter:DOUBLE:d4:s10:n0:all:cache:e0 | 3,709 ±1% | 1,869 ±3% | 1,324 ±1% | 1,811 ±2% |
| filter:DEC64:d4:s10:n0:all:cache:e0 | 8,221 ±1% | 5,791 ±5%* | — | 5,708 ±1% |
| filter:TIMESTAMP:d4:s10:n0:all:cache:e0 | 5,386 ±1% | 3,496 ±0% | 2,000 ±2% | 3,510 ±1% |
| arith:INT64:d4:s100:n50:all:cache:e0 | 19,411 ±1% | 8,580 ±1% | — | 10,338 ±1% |
| filter:INT64:d4:s10:n50:all:cache:e0 | 21,050 ±1% | 6,428 ±1% | — | 8,529 ±1% |
| arith:INT64:d4:s100:n0:all:mem:e0 | 10,076 ±1% | 6,446 ±1% | — | 6,475 ±2% |
| arith:DOUBLE:d4:s100:n0:all:mem:e0 | 8,030 ±1% | 5,593 ±2% | 5,527 ±1% | 5,598 ±1% |
| filter:INT64:d4:s10:n0:all:mem:e0 | 12,612 ±1% | 7,885 ±1% | — | 7,932 ±1% |
| conj:INT64:d1:s10:n0:all:cache:e0 | 506 ±1% | 566 ±1% | 668 ±1% | 577 ±2% |
| conj:INT64:d2:s10:n0:all:cache:e0 | 1,592 ±1% | 1,525 ±3% | 1,065 ±1% | 1,434 ±1% |
| conj:INT64:d3:s10:n0:all:cache:e0 | 2,352 ±16%* | 1,926 ±3% | 1,229 ±1% | 2,235 ±1% |
| conj:INT64:d4:s10:n0:all:cache:e0 | 3,992 ±6%* | 2,392 ±1% | 1,464 ±5% | 2,037 ±2% |
| conj:INT64:d5:s10:n0:all:cache:e0 | 4,453 ±3% | 2,991 ±1% | 1,648 ±2% | 2,541 ±1% |
| conj:INT64:d6:s10:n0:all:cache:e0 | 5,053 ±2% | 3,453 ±2% | 1,806 ±1% | 3,466 ±4% |
| conj:DOUBLE:d4:s10:n0:all:cache:e0 | 4,023 ±3% | 2,805 ±1% | 1,513 ±7%* | 2,752 ±2% |
| case:INT64:d2:s100:n0:all:cache:e0 | 8,987 ±6%* | 2,554 ±12%* | — | 2,533 ±1% |
| case:INT64:d3:s100:n0:all:cache:e0 | 10,827 ±1% | 4,189 ±3% | — | 4,034 ±1% |
| case:INT64:d4:s100:n0:all:cache:e0 | 12,250 ±3% | 3,673 ±9%* | — | 3,454 ±1% |
| case:INT64:d5:s100:n0:all:cache:e0 | 13,938 ±2% | 4,036 ±2% | — | 3,641 ±1% |
| case:DEC64:d3:s100:n0:all:cache:e0 | 10,727 ±2% | 4,208 ±1% | — | 4,220 ±1% |
| classA:DEC64:d0:s1:n0:all:cache:e0 | 2,282 ±1% | 2,474 ±1% | — | 2,471 ±1% |
| classA:DEC64:d0:s10:n0:all:cache:e0 | 2,740 ±1% | 2,502 ±1% | — | 2,508 ±1% |
| classA:DEC64:d0:s10:n0:all:mem:e0 | 14,064 ±1% | 11,833 ±1% | — | 11,436 ±3% |
| classB:DEC64:d0:s100:n0:all:cache:e0 | 4,723 ±3% | 3,354 ±1% | — | 3,676 ±1% |
| classB:DEC64:d0:s100:n0:all:mem:e0 | 20,213 ±1% | 17,828 ±1% | — | 18,568 ±1% |
| csr:DEC64:d0:s10:n0:all:cache:e0 | 138,145 ±1% | 86,390 ±9%* | — | — |
| csr:DEC64:d0:s10:n0:all:mem:e0 | 532,871 ±3% | 412,373 ±2% | — | — |
| csr:DEC64:d0:s10:n0:idx:mem:e0 | 237,657 ±15%* | 169,994 ±4% | — | — |
| probe:DEC64:d0:s100:n0:all:cache:e0 | 10,834 ±2% | 8,547 ±1% | — | — |
| probe:DEC64:d0:s100:n0:all:mem:e0 | 77,901 ±4% | 90,684 ±2% | — | — |
| arith:INT64:d4:s100:n0:all:cache:e1 | 1,837 ±1% | 4,831 ±2% | — | 4,831 ±1% |
| arith:INT64:d4:s100:n0:all:cache:e10 | 1,806 ±1% | 4,573 ±2% | — | 4,593 ±2% |
| filter:INT64:d4:s10:n0:all:cache:e1 | 1,841 ±1% | 4,722 ±1% | — | 4,555 ±2% |
| filter:INT64:d4:s10:n0:all:cache:e10 | 1,843 ±2% | 4,405 ±1% | — | 4,715 ±1% |

##### Spike: adaptivity sweeps (ns per batch)

| Cell | Interpreter | Fused | Fused + Vector API | Adaptive |
|---|---|---|---|---|
| lin:INT64:d1:s100:n0:all:cache:e0 | 1,282 ±1% | 1,205 ±1% | 713 ±11%* | — |
| lin:INT64:d1:s100:n0:bits50:cache:e0 | 2,182 ±2% | 2,159 ±2% | 1,237 ±4% | — |
| lin:INT64:d1:s100:n0:bits10:cache:e0 | 543 ±6%* | 519 ±1% | 772 ±1% | — |
| lin:INT64:d1:s100:n0:bits1:cache:e0 | 112 ±2% | 103 ±1% | 281 ±1% | — |
| lin:INT64:d1:s100:n0:idx50:cache:e0 | 1,594 ±27%* | 1,365 ±1% | — | — |
| lin:INT64:d1:s100:n0:idx10:cache:e0 | 417 ±1% | 312 ±2% | — | — |
| lin:INT64:d1:s100:n0:idx1:cache:e0 | 80 ±5% | 61 ±1% | — | — |
| lin:INT64:d4:s100:n0:all:cache:e0 | 5,192 ±4% | 4,353 ±3% | 1,460 ±5% | — |
| lin:INT64:d4:s100:n0:bits50:cache:e0 | 8,203 ±1% | 4,237 ±1% | 2,493 ±1% | — |
| lin:INT64:d4:s100:n0:bits10:cache:e0 | 2,267 ±2% | 1,255 ±1% | 1,742 ±2% | — |
| lin:INT64:d4:s100:n0:bits1:cache:e0 | 503 ±30%* | 311 ±1% | 492 ±1% | — |
| lin:INT64:d4:s100:n0:idx50:cache:e0 | 6,714 ±1% | 3,981 ±1% | — | — |
| lin:INT64:d4:s100:n0:idx10:cache:e0 | 2,191 ±39%* | 1,096 ±1% | — | — |
| lin:INT64:d4:s100:n0:idx1:cache:e0 | 273 ±3% | 149 ±1% | — | — |
| lin:INT64:d8:s100:n0:all:cache:e0 | 10,896 ±1% | 7,405 ±1% | 2,488 ±2% | — |
| lin:INT64:d8:s100:n0:bits50:cache:e0 | 17,573 ±5%* | 7,394 ±1% | 2,534 ±4% | — |
| lin:INT64:d8:s100:n0:bits10:cache:e0 | 4,402 ±6%* | 1,953 ±2% | 2,505 ±2% | — |
| lin:INT64:d8:s100:n0:bits1:cache:e0 | 855 ±1% | 464 ±1% | 635 ±3% | — |
| lin:INT64:d8:s100:n0:idx50:cache:e0 | 16,844 ±27%* | 7,039 ±1% | — | — |
| lin:INT64:d8:s100:n0:idx10:cache:e0 | 4,369 ±2% | 1,724 ±1% | — | — |
| lin:INT64:d8:s100:n0:idx1:cache:e0 | 588 ±2% | 248 ±1% | — | — |
| linf:INT64:d4:s10:n0:all:cache:e0 | 5,353 ±1% | 3,476 ±1% | 1,978 ±1% | — |
| linf:INT64:d4:s10:n0:bits50:cache:e0 | 10,541 ±1% | 3,902 ±1% | 2,392 ±4% | — |
| linf:INT64:d4:s10:n0:bits10:cache:e0 | 2,967 ±1% | 982 ±1% | 1,630 ±1% | — |
| linf:INT64:d4:s10:n0:bits1:cache:e0 | 572 ±0% | 227 ±1% | 332 ±1% | — |
| linf:INT64:d4:s10:n0:idx10:cache:e0 | 1,847 ±3% | 880 ±1% | — | — |
| arith:DOUBLE:d1:s100:n0:all:cache:e0 | 730 ±1% | 717 ±2% | 648 ±3% | — |
| arith:DOUBLE:d1:s100:n10:all:cache:e0 | 5,634 ±1% | 5,634 ±1% | 1,068 ±6%* | — |
| arith:DOUBLE:d1:s100:n50:all:cache:e0 | 5,163 ±1% | 5,160 ±1% | 1,028 ±4% | — |
| arith:DOUBLE:d4:s100:n0:all:cache:e0 | 2,893 ±1% | 1,301 ±1% | 1,143 ±9%* | — |
| arith:DOUBLE:d4:s100:n10:all:cache:e0 | 20,936 ±3% | 10,089 ±1% | 1,635 ±2% | — |
| arith:DOUBLE:d4:s100:n50:all:cache:e0 | 18,748 ±1% | 8,731 ±1% | 1,717 ±4% | — |
| lin:INT64:d1:s100:n0:all:mem:e0 | 3,526 ±0% | 3,553 ±1% | 3,269 ±1% | — |
| lin:INT64:d4:s100:n0:all:mem:e0 | 16,469 ±49%* | 7,140 ±1% | 6,513 ±1% | — |
| lin:INT64:d16:s100:n0:all:mem:e0 | 42,521 ±3% | 22,684 ±1% | 21,685 ±1% | — |
| lin:INT64:d16:s100:n0:all:cache:e0 | 20,786 ±1% | 13,803 ±1% | 5,181 ±2% | — |
| lin:INT64:d2:s100:n0:mix:cache:e0 | 2,039 ±1% | 1,525 ±2% | 1,155 ±1% | 1,035 ±3% |
| lin:INT64:d8:s100:n0:mix:cache:e0 | 8,517 ±2% | 4,336 ±3% | 2,916 ±3% | 2,782 ±4% |
| arith:DOUBLE:d4:s100:n0:mix:cache:e0 | 2,875 ±1% | 1,180 ±1% | 1,209 ±3% | 1,098 ±1% |
| linf:INT64:d4:s10:n0:mix:cache:e0 | 4,811 ±2% | 2,123 ±1% | 1,810 ±2% | 1,717 ±1% |

##### Kill criteria (facts only)

K1 fusion (fused vs interpreter, depth ≥ 4, in cache): INT64: arith d4 1.40×, arith d16 1.45×, filter d4 s0.1 1.49×, filter d4 s1 1.38×, filter d4 s10 1.51×, filter d4 s50 1.65×, filter d4 s100 1.44×; DOUBLE: arith d4 2.20×, arith d16 1.98×, filter d4 s10 1.98×; DEC64: arith d4 1.41×, arith d16 1.22× (noisy), filter d4 s10 1.42× (noisy); TIMESTAMP: arith d4 2.22× (noisy), arith d16 1.52×, filter d4 s10 1.54×

K2 memory-bound (fused vs interpreter): csr:DEC64:d0:s10:n0:all:cache:e0 1.60× (noisy); csr:DEC64:d0:s10:n0:all:mem:e0 1.29×; csr:DEC64:d0:s10:n0:idx:mem:e0 1.40× (noisy); probe:DEC64:d0:s100:n0:all:cache:e0 1.27×; probe:DEC64:d0:s100:n0:all:mem:e0 0.86×

K3 explicit SIMD, after C2 (fused vs fused + Vector API), best facts: arith:DOUBLE:d4:s100:n10:all:cache:e0 6.17×; arith:DOUBLE:d4:s100:n50:all:cache:e0 5.09×; arith:DOUBLE:d1:s100:n50:all:cache:e0 5.02×; arith:TIMESTAMP:d16:s100:n0:all:cache:e0 3.02×; lin:INT64:d4:s100:n0:all:cache:e0 2.98×; lin:INT64:d8:s100:n0:all:cache:e0 2.98×; losses (facts): conj:INT64:d1:s10:n0:all:cache:e0 0.85×; lin:INT64:d8:s100:n0:bits10:cache:e0 0.78×; lin:INT64:d8:s100:n0:bits1:cache:e0 0.73×; lin:INT64:d4:s100:n0:bits10:cache:e0 0.72×; linf:INT64:d4:s10:n0:bits1:cache:e0 0.68×; lin:INT64:d1:s100:n0:bits10:cache:e0 0.67×

##### Cold path (median of 5 fresh JVMs per row; cold-path CPUs: one each of cores 1 and 2)

| Cell | Backend | Generate + compile ms | First batch µs | C2 at batch | Mean µs/batch before C2 | Steady ns/batch | Warm interpreter ns/batch | Break-even batches (5 runs) |
|---|---|---|---|---|---|---|---|---|
| arith:INT64:d16:s100:n0:all:cache:e0 | FUSED | 95.3 | 1,070 | 405 | 215.0 | 14,387 | 20,300 | 32889, 34195, 37446, 38462, 38838 |
| arith:INT64:d16:s100:n0:all:cache:e0 | FUSED_CLASSFILE | 19.2 | 2,577 | 415 | 215.1 | 14,293 | 20,187 | 22645, 24068, 24655, 25125, 29016 |
| arith:TIMESTAMP:d8:s100:n0:all:cache:e0 | FUSED | 56.5 | 691 | 392 | 125.9 | 7,563 | 12,145 | -1, -1, 26142, 29329, 30033 |
| arith:TIMESTAMP:d8:s100:n0:all:cache:e0 | FUSED_CLASSFILE | 10.6 | 643 | 400 | 123.2 | 7,145 | 10,159 | 17746, 25709, 33271, 34199, 45784 |
| arith:TIMESTAMP:d8:s100:n0:all:cache:e0 | FUSED_VECTOR | 107.1 | 42,633 | 346 | 1,007.9 | 2,564 | 12,666 | -1, -1, -1, -1, 46267 |
| classA:DEC64:d0:s10:n0:all:cache:e0 | FUSED | 25.6 | 166 | 466 | 36.0 | 2,746 | 3,841 | -1, -1, 40653, 45106, 48465 |
| classA:DEC64:d0:s10:n0:all:cache:e0 | FUSED_CLASSFILE | 9.6 | 153 | 478 | 29.4 | 2,723 | 3,846 | 23406, 31962, 33121, 36672, 41208 |
| filter:DOUBLE:d4:s10:n0:all:cache:e0 | FUSED | 20.2 | 258 | 508 | 43.1 | 1,797 | 4,020 | 29386, 31552, 33105, 36213, 36872 |
| filter:DOUBLE:d4:s10:n0:all:cache:e0 | FUSED_CLASSFILE | 9.9 | 242 | 536 | 41.8 | 1,709 | 3,998 | 20692, 21892, 23460, 24531, 27588 |
| filter:DOUBLE:d4:s10:n0:all:cache:e0 | FUSED_VECTOR | 58.7 | 24,242 | 584 | 361.4 | 1,375 | 3,939 | -1, -1, -1, -1, -1 |
| filter:INT64:d4:s10:n0:all:cache:e0 | FUSED | 24.8 | 353 | 357 | 67.8 | 3,502 | 6,018 | 24211, 28762, 29760, 31807, 33671 |
| filter:INT64:d4:s10:n0:all:cache:e0 | FUSED_CLASSFILE | 7.3 | 350 | 364 | 75.1 | 3,990 | 5,827 | 30319, 33422, 35716, 37806, 38557 |

A break-even of -1 means the compiled stage had not repaid its cost within 50 000 batches.

##### Tiering replay: total time of a query of L batches, interpreting the first N then compiling (median run, ms)

| Cell (backend) | L | interpret only | N=0 | N=16 | N=64 | N=256 | N=1000 | N=10000 | best |
|---|---|---|---|---|---|---|---|---|---|
| arith:INT64:d16 (FUSED) | 16 | 0.32 | 92.70 | 0.32 | 0.32 | 0.32 | 0.32 | 0.32 | never |
| arith:INT64:d16 (FUSED) | 64 | 1.28 | 114.69 | 112.77 | 1.28 | 1.28 | 1.28 | 1.28 | never |
| arith:INT64:d16 (FUSED) | 256 | 5.13 | 141.99 | 140.12 | 134.27 | 5.13 | 5.13 | 5.13 | never |
| arith:INT64:d16 (FUSED) | 1,000 | 20.05 | 226.91 | 227.00 | 227.24 | 228.33 | 20.05 | 20.05 | never |
| arith:INT64:d16 (FUSED) | 10,000 | 200.54 | 358.82 | 358.91 | 359.16 | 360.30 | 364.79 | 200.54 | never |
| arith:INT64:d16 (FUSED) | 50,000 | 1,002.70 | 925.23 | 925.31 | 925.60 | 926.85 | 931.44 | 987.26 | N=0 |
| arith:INT64:d16 (FUSED_CLASSFILE) | 16 | 0.32 | 27.73 | 0.32 | 0.32 | 0.32 | 0.32 | 0.32 | never |
| arith:INT64:d16 (FUSED_CLASSFILE) | 64 | 1.29 | 48.68 | 46.77 | 1.29 | 1.29 | 1.29 | 1.29 | never |
| arith:INT64:d16 (FUSED_CLASSFILE) | 256 | 5.17 | 75.21 | 73.33 | 67.64 | 5.17 | 5.17 | 5.17 | never |
| arith:INT64:d16 (FUSED_CLASSFILE) | 1,000 | 20.19 | 156.46 | 156.56 | 156.86 | 157.86 | 20.19 | 20.19 | never |
| arith:INT64:d16 (FUSED_CLASSFILE) | 10,000 | 201.87 | 288.71 | 288.81 | 289.12 | 290.28 | 295.11 | 201.87 | never |
| arith:INT64:d16 (FUSED_CLASSFILE) | 50,000 | 1,009.35 | 859.66 | 859.76 | 860.03 | 861.19 | 865.65 | 918.74 | N=0 |
| arith:TIMESTAMP:d8 (FUSED) | 16 | 0.19 | 66.84 | 0.19 | 0.19 | 0.19 | 0.19 | 0.19 | never |
| arith:TIMESTAMP:d8 (FUSED) | 64 | 0.78 | 79.40 | 78.29 | 0.78 | 0.78 | 0.78 | 0.78 | never |
| arith:TIMESTAMP:d8 (FUSED) | 256 | 3.11 | 95.27 | 94.15 | 90.74 | 3.11 | 3.11 | 3.11 | never |
| arith:TIMESTAMP:d8 (FUSED) | 1,000 | 12.14 | 143.05 | 143.12 | 143.34 | 144.18 | 12.14 | 12.14 | never |
| arith:TIMESTAMP:d8 (FUSED) | 10,000 | 121.45 | 215.93 | 216.01 | 216.23 | 217.18 | 220.46 | 121.45 | never |
| arith:TIMESTAMP:d8 (FUSED) | 50,000 | 607.25 | 513.81 | 513.87 | 514.08 | 515.02 | 518.41 | 560.60 | N=0 |
| arith:TIMESTAMP:d8 (FUSED_CLASSFILE) | 16 | 0.16 | 17.95 | 0.16 | 0.16 | 0.16 | 0.16 | 0.16 | never |
| arith:TIMESTAMP:d8 (FUSED_CLASSFILE) | 64 | 0.65 | 30.41 | 29.24 | 0.65 | 0.65 | 0.65 | 0.65 | never |
| arith:TIMESTAMP:d8 (FUSED_CLASSFILE) | 256 | 2.60 | 45.60 | 44.53 | 41.31 | 2.60 | 2.60 | 2.60 | never |
| arith:TIMESTAMP:d8 (FUSED_CLASSFILE) | 1,000 | 10.14 | 92.68 | 92.72 | 92.87 | 93.39 | 10.14 | 10.14 | never |
| arith:TIMESTAMP:d8 (FUSED_CLASSFILE) | 10,000 | 101.44 | 163.80 | 163.85 | 163.99 | 164.50 | 166.52 | 101.44 | never |
| arith:TIMESTAMP:d8 (FUSED_CLASSFILE) | 50,000 | 507.20 | 460.64 | 460.68 | 460.81 | 461.29 | 463.13 | 488.21 | N=0 |
| classA:DEC64:d0 (FUSED) | 16 | 0.06 | 20.29 | 0.06 | 0.06 | 0.06 | 0.06 | 0.06 | never |
| classA:DEC64:d0 (FUSED) | 64 | 0.24 | 25.25 | 24.89 | 0.24 | 0.24 | 0.24 | 0.24 | never |
| classA:DEC64:d0 (FUSED) | 256 | 0.97 | 29.88 | 29.57 | 28.69 | 0.97 | 0.97 | 0.97 | never |
| classA:DEC64:d0 (FUSED) | 1,000 | 3.77 | 49.88 | 49.90 | 49.27 | 43.30 | 3.77 | 3.77 | never |
| classA:DEC64:d0 (FUSED) | 10,000 | 37.71 | 74.03 | 74.04 | 74.10 | 74.30 | 75.13 | 37.71 | never |
| classA:DEC64:d0 (FUSED) | 50,000 | 188.55 | 186.73 | 186.75 | 186.80 | 187.01 | 187.92 | 197.08 | N=0 |
| classA:DEC64:d0 (FUSED_CLASSFILE) | 16 | 0.06 | 12.42 | 0.06 | 0.06 | 0.06 | 0.06 | 0.06 | never |
| classA:DEC64:d0 (FUSED_CLASSFILE) | 64 | 0.25 | 15.48 | 15.22 | 0.25 | 0.25 | 0.25 | 0.25 | never |
| classA:DEC64:d0 (FUSED_CLASSFILE) | 256 | 0.99 | 19.45 | 19.18 | 18.35 | 0.99 | 0.99 | 0.99 | never |
| classA:DEC64:d0 (FUSED_CLASSFILE) | 1,000 | 3.86 | 36.49 | 36.52 | 36.59 | 36.83 | 3.86 | 3.86 | never |
| classA:DEC64:d0 (FUSED_CLASSFILE) | 10,000 | 38.62 | 60.55 | 60.56 | 60.61 | 60.82 | 61.50 | 38.62 | never |
| classA:DEC64:d0 (FUSED_CLASSFILE) | 50,000 | 193.10 | 175.13 | 175.15 | 175.20 | 175.45 | 176.33 | 186.71 | N=0 |
| filter:DOUBLE:d4 (FUSED) | 16 | 0.06 | 23.32 | 0.06 | 0.06 | 0.06 | 0.06 | 0.06 | never |
| filter:DOUBLE:d4 (FUSED) | 64 | 0.26 | 29.58 | 29.05 | 0.26 | 0.26 | 0.26 | 0.26 | never |
| filter:DOUBLE:d4 (FUSED) | 256 | 1.03 | 35.47 | 35.04 | 33.75 | 1.03 | 1.03 | 1.03 | never |
| filter:DOUBLE:d4 (FUSED) | 1,000 | 4.03 | 61.39 | 61.43 | 61.53 | 56.69 | 4.03 | 4.03 | never |
| filter:DOUBLE:d4 (FUSED) | 10,000 | 40.25 | 80.86 | 80.89 | 80.98 | 81.31 | 82.59 | 40.25 | never |
| filter:DOUBLE:d4 (FUSED) | 50,000 | 201.25 | 170.78 | 170.81 | 170.92 | 171.33 | 172.74 | 188.83 | N=0 |
| filter:DOUBLE:d4 (FUSED_CLASSFILE) | 16 | 0.06 | 8.81 | 0.06 | 0.06 | 0.06 | 0.06 | 0.06 | never |
| filter:DOUBLE:d4 (FUSED_CLASSFILE) | 64 | 0.25 | 13.72 | 13.30 | 0.25 | 0.25 | 0.25 | 0.25 | never |
| filter:DOUBLE:d4 (FUSED_CLASSFILE) | 256 | 0.99 | 19.35 | 18.95 | 17.70 | 0.99 | 0.99 | 0.99 | never |
| filter:DOUBLE:d4 (FUSED_CLASSFILE) | 1,000 | 3.87 | 43.31 | 43.34 | 43.44 | 37.51 | 3.87 | 3.87 | never |
| filter:DOUBLE:d4 (FUSED_CLASSFILE) | 10,000 | 38.74 | 60.62 | 60.65 | 60.73 | 61.03 | 62.23 | 38.74 | never |
| filter:DOUBLE:d4 (FUSED_CLASSFILE) | 50,000 | 193.70 | 141.55 | 141.58 | 141.67 | 142.09 | 143.73 | 163.00 | N=0 |
| filter:INT64:d4 (FUSED) | 16 | 0.10 | 29.76 | 0.10 | 0.10 | 0.10 | 0.10 | 0.10 | never |
| filter:INT64:d4 (FUSED) | 64 | 0.39 | 36.63 | 36.03 | 0.39 | 0.39 | 0.39 | 0.39 | never |
| filter:INT64:d4 (FUSED) | 256 | 1.54 | 44.97 | 44.37 | 42.62 | 1.54 | 1.54 | 1.54 | never |
| filter:INT64:d4 (FUSED) | 1,000 | 6.02 | 64.19 | 64.22 | 64.34 | 64.80 | 6.02 | 6.02 | never |
| filter:INT64:d4 (FUSED) | 10,000 | 60.18 | 101.60 | 101.64 | 101.72 | 102.04 | 103.34 | 60.18 | never |
| filter:INT64:d4 (FUSED) | 50,000 | 300.90 | 254.08 | 254.12 | 254.23 | 254.70 | 256.57 | 277.54 | N=0 |
| filter:INT64:d4 (FUSED_CLASSFILE) | 16 | 0.09 | 18.81 | 0.09 | 0.09 | 0.09 | 0.09 | 0.09 | never |
| filter:INT64:d4 (FUSED_CLASSFILE) | 64 | 0.37 | 26.82 | 26.22 | 0.37 | 0.37 | 0.37 | 0.37 | never |
| filter:INT64:d4 (FUSED_CLASSFILE) | 256 | 1.49 | 35.04 | 34.47 | 32.70 | 1.49 | 1.49 | 1.49 | never |
| filter:INT64:d4 (FUSED_CLASSFILE) | 1,000 | 5.83 | 54.38 | 54.40 | 54.47 | 54.77 | 5.83 | 5.83 | never |
| filter:INT64:d4 (FUSED_CLASSFILE) | 10,000 | 58.27 | 96.01 | 96.03 | 96.08 | 96.29 | 97.14 | 58.27 | never |
| filter:INT64:d4 (FUSED_CLASSFILE) | 50,000 | 291.35 | 267.70 | 267.72 | 267.81 | 268.17 | 269.48 | 284.51 | N=0 |

K5 backend: generate + compile in a warm JVM (CompileBenchmark, µs; all noisy by nature): filter:INT64:d4 FUSED 6,385, FUSED_CLASSFILE 334; filter:DOUBLE:d4 FUSED 5,129, FUSED_VECTOR 7,275, FUSED_CLASSFILE 222; arith:INT64:d16 FUSED 16,803, FUSED_CLASSFILE 807; arith:TIMESTAMP:d8 FUSED 10,583, FUSED_VECTOR 14,685, FUSED_CLASSFILE 494; classA:DEC64:d0 FUSED 4,891, FUSED_CLASSFILE 253

ClassFile run time against Janino (time ratio, above 1 is slower), worst facts: filter:INT64:d4:s10:n50:all:cache:e0 1.33; arith:INT64:d4:s100:n50:all:cache:e0 1.20; conj:INT64:d3:s10:n0:all:cache:e0 1.16; classB:DEC64:d0:s100:n0:all:cache:e0 1.10; filter:INT64:d4:s10:n0:all:cache:e10 1.07

Class unloading (2 000 stages): FUSED unloaded 2000, metaspace after 5.6 MB, 3,453 µs per class; FUSED_CLASSFILE unloaded 2000, metaspace after 2.2 MB, 486 µs per class

K6 kernel form (time ratio CALL / INLINE; above 1 means hand-inlined is faster): arith:INT64:d4 INTERP 0.947, FUSED 0.978; arith:INT64:d8 INTERP 0.955, FUSED 0.961; arith:DEC64:d4 INTERP 0.958, FUSED 1.051; arith:DEC64:d8 INTERP 0.976, FUSED 0.997; arith:TIMESTAMP:d4 INTERP 0.960, FUSED 1.074; filter:DEC64:d4 INTERP 0.966, FUSED 1.001

K7 adaptivity over 40 sweep cells: geo-mean ns/batch fixed INTERPRETER 2,895, FUSED 1,710, FUSED_VECTOR 1,291; per-cell best 1,178. Best fixed: FUSED_VECTOR; per-cell best beats it by ≥ 1.2× on 8 of 40 cells (20%, criterion 25 %). Fitted rule "vector blocks when at least t % of rows are selected, else scalar fused; never the interpreter": best t = 25 %, keeps 99% of the per-cell-best gain (criterion 80 %).

Mix cells (adaptive chooser against the better pure form): lin:INT64:d2:s100:n0:mix:cache:e0 adaptive 1,035 vs best pure 1,155 ns; lin:INT64:d8:s100:n0:mix:cache:e0 adaptive 2,782 vs best pure 2,916 ns; arith:DOUBLE:d4:s100:n0:mix:cache:e0 adaptive 1,098 vs best pure 1,180 ns; linf:INT64:d4:s10:n0:mix:cache:e0 adaptive 1,717 vs best pure 1,810 ns

K7 third condition (mix cells with single-density counterparts): lin:INT64:d8:s100:n0:mix:cache:e0: adaptive 2,782 ns against 1,860 for the better pure form per density measured alone (+50%); vector blocks alone 2,041, mixed 2,916 (+43%); linf:INT64:d4:s10:n0:mix:cache:e0: adaptive 1,717 ns against 1,395 for the better pure form per density measured alone (+23%); vector blocks alone 1,583, mixed 1,810 (+14%)

Variant 5, `-XX:-UseSuperWord` (ns per batch, off against on): arith:INT64:d1:cache INTERP 1,274 vs 2,477, FUSED 1,204 vs 1,585; arith:INT64:d4:cache INTERP 4,817 vs 4,862, FUSED 3,484 vs 3,462; arith:DOUBLE:d4:cache INTERP 3,005 vs 2,893, FUSED 1,425 vs 1,301; arith:TIMESTAMP:d4:cache INTERP 5,174 vs 10,724, FUSED 4,521 vs 4,835; filter:INT64:d4:cache INTERP 6,505 vs 5,451, FUSED 3,631 vs 3,618; conj:INT64:d3:cache INTERP 2,364 vs 2,352, FUSED 1,941 vs 1,926; arith:INT64:d4:mem INTERP 9,985 vs 10,076, FUSED 6,315 vs 6,446

Repeats (phase 7) against the grid: arith:INT64:d4 INTERPRETER -1.6%; arith:INT64:d4 FUSED -1.2%; filter:DOUBLE:d4 FUSED -1.5%; filter:DOUBLE:d4 FUSED_VECTOR +4.9%; classA:DEC64:d0 INTERPRETER -2.1%; classA:DEC64:d0 FUSED -1.3%
