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
| 4 | spike full grid, cold path, `-XX:-UseSuperWord`, one `PrintInlining` diagnostic run | 120 min |
| 5 | calibration 2 | 15 min |
| 6 | Ladybug4j LDBC SF0.1: `interpreted`, `eager`, `tiered` × 1, 4 workers; temporal `small` coverage | 75 min |
| 7 | repeats: one query per class natively at `small`, five LDBC queries in Ladybug4j, three spike cells | 30 min |
| 8 | calibration 3, collect, copy results back | 15 min |

Total bound: 8 h. If a phase overruns, the kit skips to the next phase and records the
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

### D6. Kill criteria (proposed; the maintainer accepts them before the session)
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

### D7. What the Ladybug4j snapshot is
The phase 6 numbers are facts about Ladybug4j at this commit, not the change 148 gate: no
target is fixed and no decision rests on them beyond aiming changes 105–116. Native times
exclude result reading while Java times include Arrow export, drain and checksum (change 103
D5); every comparison states this bias, which favors native.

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

To be filled after the session (D3–D7), including the change 103 baseline report (its D10).
