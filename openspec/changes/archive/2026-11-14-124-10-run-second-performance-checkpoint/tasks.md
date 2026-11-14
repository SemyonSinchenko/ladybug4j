# Tasks

## 1. Decisions

- [x] 1.1 Record in design.md the maintainer's answers to the open questions (instances and hours, dataset pre-build, tree ladder, JMH query set, SF3, write-up), with dates. Do not start task 6 before they are recorded.

## 2. Runner additions (design D4)

- [x] 2.1 Add the execution series and the per-execution phase split to the Java runner and its result document, with sampling above 20,000 executions; update the help text and the document tests.
- [x] 2.2 Add the process scheduling facts (context switches, page faults, threads, safepoints), absent where the platform has no source; add tests with a missing source.
- [x] 2.3 Add `--engine-option` with the allowlist of design D4, validated before any query runs and recorded in the result document; add tests for every allowed name, an unknown name, and an invalid value.
- [x] 2.4 Add the load latency percentiles and the 10-second throughput windows to load mode and its document; add tests.

## 3. Datasets (design D5)

- [x] 3.1 Add the typed `large` scale to the generator and the manifest (parameters and native counts); add the `large` core query file.
- [x] 3.2 Add the fan-out ladder generator, its query templates and generated query files, manifest pins, and `make` targets; add an offline determinism and exact-out-degree test at a reduced size.
- [x] 3.3 Build the fan-out ladder locally at full size once and record the native counts in the manifest; do not build typed `large` locally.

## 4. Kit (design D1-D3, D6-D11)

- [x] 4.1 Add the profiles `checkpoint2-a` and `checkpoint2-b` with the phases, bounds, expected minutes, protected phases, and drop orders of design D8; add the tree ladder and the idle-state record and restore (D2).
- [x] 4.2 Extend `checkpoint.py report` with the family tables, the cost decomposition, the candidate-problems ranking, and the environment-sensitivity tables of design D10; add an offline report test on a fixture result tree.
- [x] 4.3 Dry-run both profiles on the laptop (correctness only, no timing recorded) and recalibrate the expected minutes from the dry run and the 124.1 and 124.9 sessions.

## 5. Gates before the sessions

- [ ] 5.1 Run `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon`, and `git diff --check`; make the tree tarballs.

## 6. Sessions

- [x] 6.1 With the instances from the maintainer, sync, provision if needed, start both profiles, and watch them; fetch the results into `.agents-memory/124-10/` and restore the idle states.
- [x] 6.2 Run the offline report and write design.md "Session report": setup, stability, coverage and correctness, the family tables with fact or noisy labels, and the ranked candidate problems.

## 7. Decision and archive

- [x] 7.1 Present the report to the maintainer and record the decision (changes to open, reorder, or drop) in design.md.
- [x] 7.2 Regenerate `support-matrix.json` and `build-manifest.json`, archive with `/openspec-archive-change` syncing the delta, and verify no stale requirement remains. The maintainer commits from the host.
