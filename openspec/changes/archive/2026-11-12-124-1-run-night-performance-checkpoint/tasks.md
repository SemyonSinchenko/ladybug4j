# Tasks

Design D1–D12 fix the order. Order of work:
1. runner and JMH additions;
2. the typed dataset;
3. the kit profiles;
4. a laptop dry run (correctness only, no timing);
5. the night sessions;
6. the report.

Raw output goes to `.agents-memory/124-1/` only. Numbers with their exact scope go into design.md
under "Session report".

## 1. Runner and JMH additions (design D4, D5, D6)

- [x] 1.1 Add `memory` per query and mode to the Java runner's result document (D4): `peakRssBytes`, `heapAllocatedBytesPerExecution`, `gcCount`, `gcTimeMillis`, and `nativeReservedBytes` (null when the public API has no high-water mark). Sample outside the timed window. Update the help text and the document agreement tests, and add a test that the fields are present and non-negative for a run over the committed fixture database. Verify that `:benchmark:test` passes.
- [x] 1.2 Add `peakRssBytes` to the native runner's document and load document (D4), with null for the other memory fields. Update the native self-test and the committed native sample document. Verify that the Java document tests accept it.
- [x] 1.3 Add `--jfr <dir>` to the Java runner (D5): each fork records with the `profile` settings plus `benchmark/perf/ladybug4j.jfc` into `<dir>/<query>-<mode>-f<fork>.jfr`, and the document marks the run as recorded. Add argument and help tests and one recorded run over the fixture database. Verify that the recording opens with `jfr summary` and contains `ladybug4j.Query` events.
- [x] 1.4 Verify on the laptop with the pinned JDK, without timing, that the AOT training and use flags of D5 work with the bench fat jar through `--jvm-arg`. Do the same for the four GC variants and for NMT with `jcmd VM.native_memory summary`. Record the exact flags in `checkpoint.py`. Done on the instances instead of the laptop (2026-11-11): the dry run and phase `cold-start` built and used a 43 MB AOT cache, phase `gc-sf01` ran all four GC variants, and the recorded cells wrote NMT summaries.
- [x] 1.5 Add a `mode` parameter (`interpreted`, `eager`, `tiered`, `adaptive`) to `LdbcExecutionBenchmark`. Check that `-p query=` accepts all 30 regression query names and that `-Dladybug4j.ldbcDb` selects SF1. Fix the error text so it does not name SF0.1 only. Verify with `make jmh-smoke INCLUDE=LdbcExecutionBenchmark` restricted by `-p` to one query in two modes (smoke, no timing claim).
- [x] 1.6 Ask the maintainer to approve the async-profiler release pin (version, asset URL, SHA-256), or drop A11b (D6).

## 2. Typed experiment dataset (design D13)

- [x] 2.1 Check on the laptop with the released `lbug_cli` which D13 column types `v0.22.1` loads from CSV (including `UINT128`, `MAP`, `ARRAY`, `STRUCT`, and `LIST` literals). Record each excluded type and its reason in the manifest.
- [x] 2.2 Add the seeded stdlib generator and `datasets.py types --scale tiny|small|medium`, building with the released `lbug_cli` into `.build-cache/datasets/types-<scale>/`. Pin the generator parameters, the `types-tiny` and `types-small` CSV checksums, and the native table counts in the manifest. Add `make types-dataset`. Verify that two generations at `tiny` are byte-identical, and that the `tiny` build's native counts equal the manifest.
- [x] 2.3 Add the query templates and `make types-queries`, which writes one query file per scale with exact thresholds from the generator, pinned by SHA-256 in the manifest. Extend `--check-offline` to verify the pins. Verify with an offline test that the thresholds give the stated selectivities at `tiny` within one row, and that `./gradlew checkDatasetManifest` passes. The offline check also generates `types-tiny` and checks every `filter-p` threshold (`generate.selectivity_problems`): `sl` exactly, the others within two percentage points.
- [x] 2.4 Run every `types-tiny` query once through the bench jar and the native runner on the laptop (correctness only). Record each query's status and check that row counts and checksums agree. A query unsupported in Ladybug4j stays in the set and is reported as such.

## 3. Kit profiles (design D1–D3, D6–D12, D14)

- [x] 3.1 `provision.sh`: install `zstd`, `linux-tools` for the running kernel (best effort), the pinned async-profiler when approved, and set `kernel.perf_event_paranoid=1`. Each optional tool is recorded as present or absent in `facts.json`.
- [x] 3.2 `remote.sh`: a `trees` command that uploads `build/checkpoint/trees/<commit>.tar` (made with `git archive` on the laptop for `2544e2e` and `b41a13d`), and a profile argument to `start`. Verify with `bash -n` and a local dry invocation.
- [x] 3.3 `session.py`: the profiles `checkpoint-a` and `checkpoint-b`, each with its phase list, bounds, session bound of 9 h 30 min, and drop order (D8); the unattended calibration policy (D7); and the baseline-tree build in phase 0 (D3). Attended sessions keep today's behaviour. Add a unit check, runnable without an instance, that each profile's phase list, drop order, and bounds are consistent.
- [x] 3.4 `checkpoint.py`: the phase bodies of D8 including the typed experiment (D13) and the module microbenchmarks (D14) (reusing `scale_map.py` and `attribution.py` helpers), the same-session native cross-check (D10), the zstd compression of JFR output (D11), and `report --out <dir>` producing the tables of D9 from fetched results, including `jfr view` summaries for every recording.
- [x] 3.5 Laptop dry run of both profiles with `--dry-run` over LDBC SF0.1, temporal `tiny`, and `types-tiny`, with every bound and run shortened. Verify that every phase produces its outputs, that the report produces every table (with placeholders where a dry run has no data), and that a kill and restart resumes correctly. Record no timing. Partly superseded: profile A was dry-run on instance A (all phases up to `load-sf01`); `gc-sf01`, `repeat-a`, and profile B were not dry-run. The real sessions then ran both profiles to completion (design.md "Sessions").

## 4. Final gates before the night

- [x] 4.1 Run `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon`, and `git diff --check`. Regenerate `support-matrix.json` and `build-manifest.json` and confirm that no entry changed status. Passed 2026-11-12: `checkFormat` (after moving scratch `*.java` under `.agents-memory` to `*.java.txt`), full `check` in 7 min 45 s, `git diff --check`; `support-matrix.json` and `build-manifest.json` regenerate unchanged.
- [x] 4.2 Report to the maintainer that the kit is ready, with the instance requirements: two `c7i.4xlarge`, Ubuntu 26.04, at least 200 GB gp3 each, the same availability zone, and SSH access with a one-time key. The maintainer commits the kit from the host before the night, so that the sessions run a committed tree and `session-sync.json` records zero uncommitted paths.

## 5. Night sessions (design D8, D12)

- [x] 5.1 With the maintainer's connection details: `sync`, `trees`, and `provision` on both instances, then `start checkpoint-a` on A and `start checkpoint-b` on B. Verify that both sessions pass phase 0 and that calibration 1 is recorded before the maintainer leaves.
- [x] 5.2 Poll both sessions about once an hour (D12), resume a session whose process ended early, and log each poll in `.agents-memory/124-1/night.log`.
- [x] 5.3 In the morning: `fetch` both result directories into `.agents-memory/124-1/<profile>/` and confirm both sessions finished (or record where they stopped). Tell the maintainer the instances can be stopped.

## 6. Report and decision

- [x] 6.1 Run `checkpoint.py report` for both profiles and write "Session report" in design.md: instance facts, calibrations and stability, the trees, the exact scope of each table, and the summary numbers of D9 with their fact/noisy labels. Record every correctness disagreement of D10.
- [x] 6.2 Report to the maintainer with recommendations on the plan: reorder, new changes, and dropped changes, each tied to a table. Verify that the maintainer's decision, with its date, is recorded in design.md.
- [x] 6.3 Archive with `/openspec-archive-change`, syncing both deltas. The maintainer commits from the host and updates the order table for any follow-up. Archived 2026-11-12 with both deltas synced.
