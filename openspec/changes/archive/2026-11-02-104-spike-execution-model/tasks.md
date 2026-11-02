# Tasks

## 1. Spike sources (local; correctness and smoke only, no timings recorded)

- [x] 1.1 Add a JMH source set to `spike` with Arrow-layout off-heap batches (`MemorySegment` data, validity bitmaps, ALL/INDEXED/BITMASK selections, 2048 rows) and a row reference evaluator for every grid expression
- [x] 1.2 Implement variant 1, the tuned vectorized interpreter: one kernel per operator per batch, reused intermediates, selections refined in place; add an allocation-budget test (zero bytes per steady-state batch)
- [x] 1.3 Implement variant 2 (Janino fused loop), variant 3 (variant 2 with Vector API blocks for fixed-width comparisons and arithmetic) and variant 4 (ClassFile API, hidden class) from one expression description; generate only from typed trees, never from text
- [x] 1.4 Add the expression grid (depth 1–16; `INT64`, `DOUBLE`, `DECIMAL(18,2)` in `INT64`, `DECIMAL(38,10)` in `INT128`, timestamp/interval; conjunctions 1–6; `CASE` 2–5; selectivity 0.1–100 %; nulls 0/10/50 %; L1/L2 and main-memory working sets) including the change 103 class A and B predicate shapes
- [x] 1.5 Add the memory-bound shapes (CSR-like gather, hash probe then predicate) and the error-order protocol benchmarks (errors rare and frequent)
- [x] 1.6 Add the cold-path benchmarks: generation and compile time per backend, batches until C2 compiles the hot method (JFR `jdk.Compilation`), time per batch before that, break-even batch count against variant 1
- [x] 1.7 Add tests that every variant equals the row reference on every grid cell, including nulls, empty and tail batches, sliced buffers and each selection form; verify `./gradlew :spike:test` passes
- [x] 1.8 Add `make spike-smoke` (the `smoke` preset over the spike, finite timeout, `make help` line); verify it runs to completion locally and record no number from it
- [x] 1.9 Add the adaptivity sweeps of kill criterion K7 (two-axis grids, per-batch density changes) and variant 6, the adaptive chooser; cover them in the equivalence and allocation tests

## 2. Remote session kit

- [x] 2.1 Add `benchmark/harness/remote/` with a provisioning script for a fresh Ubuntu 26.04 (or 24.04) x86-64 instance: packages of design D1, Temurin JDK 25 tarball pinned by URL and SHA-256, no other downloads except the pinned dataset and release assets
- [x] 2.2 Add the session script: phases 0–8 of design D4 in order, each under `timeout`, resumable (a finished phase is skipped on restart), logging to one results directory, run inside `tmux`
- [x] 2.3 Record instance facts (design D2): `lscpu -e`, CPU flags, kernel, microcode, memory, instance type from the metadata service, steal time from `/proc/stat` before and after each phase; derive the CPU placement from the core map
- [x] 2.4 Implement the calibration (design D3) and the stability verdict, written as a small JSON summary next to the results
- [x] 2.5 Dry-run phases 0–2 of the kit in the development container against `tiny` with every bound shortened; verify restart skips finished phases
- [x] 2.6 Tell the maintainer the kit and the spike are ready, with the instance type, OS, volume and expected cost; wait for the instance and the one-time key

## 3. Kill criteria

- [x] 3.1 Ask the maintainer to accept or amend the kill criteria K1–K7 and the noise rule of design D3–D6 before the session; record the accepted text in `design.md`

## 4. Session (one dedicated instance, design D1–D4)

- [x] 4.1 Provision, sync the repository (without `.build-cache`, `build` directories and `ladybug/`), build, and run `:benchmark:test` and `:spike:test` on the instance
- [x] 4.2 Build LDBC SF0.1 and temporal `tiny`, `small`, `medium`, `large`; verify `tiny` and `small` match their pins and that `capture-temporal` at `small` reproduces the committed captures (rows and both checksums) on this machine
- [x] 4.3 Run calibration 1; stop the session if it fails the noise rule and report why
- [x] 4.4 Native baseline (change 103 D10): `small` and `medium` with 1 and 4 threads, `large` classes A and B with 1 and 4 threads, LDBC SF0.1 with 1 and 4 threads (class C at `medium` not run: one execution exceeds the session's fork timeouts; see the Session report)
- [x] 4.5 Spike full grid and adaptivity sweeps with the cold-path recordings, variants 1 and 2 again under `-XX:-UseSuperWord`, one `-XX:+PrintInlining` diagnostic run of the kernel-form cells
- [x] 4.6 Run calibration 2
- [x] 4.7 Ladybug4j through `make bench-run`: LDBC SF0.1 in `interpreted`, `eager`, `tiered` with 1 and 4 workers; the temporal workload at `small` in `interpreted` (coverage: status and diagnostic per query)
- [x] 4.8 Repeats of design D4 phase 7, calibration 3; copy every raw output into `.agents-memory/104/aws/<date>/`; confirm the instance holds nothing the maintainer needs before it is terminated

## 5. Report and decision

- [x] 5.1 Record in `design.md` "Session report": instance facts, the three calibrations and the stability verdict, and every number with its spread and `fact`/`noisy` label
- [x] 5.2 Record the change 103 baseline: per workload query cold total, warm median and p95, rows, at each scale and thread count; class C time against length bound 2, 3, 4 next to the counting form's path count, stating whether native cost follows enumerated or valid paths and reconciling with the H3 verdict; scaling `small` → `medium` → `large`
- [x] 5.3 Record the Ladybug4j snapshot against native for LDBC SF0.1 per mode and worker count with the bias of design D7, and the temporal coverage table
- [x] 5.4 Record the decision: crossover map, adaptivity verdict (K7: fixed, per-cell best, and fitted rule over the sweeps; the tiering replay of D8), bytecode backend for change 105, Vector API policy, tiering policy for change 107, kernel definition form, and each kill criterion evaluated
- [x] 5.5 Ask the maintainer to accept the outcome; then update the "Research thesis" section of `openspec/README.md` with it

## 6. Integration

- [x] 6.1 Confirm `support-matrix.json` is unchanged in status, regenerate `build-manifest.json`, and run `timeout 600s ./gradlew checkFormat --no-daemon` and `timeout 600s ./gradlew check --no-daemon`
- [x] 6.2 Run `git diff --check` and `git status --porcelain`, and verify nothing belonging to the change is untracked
