# Tasks

## 1. Pins and manifest skeleton

- [x] 1.1 Add the `lbug_cli` release pin (URL, size, SHA-256 `554b279f…5050`, reported `Lbug 0.22.1`) to `tools/lbug_oracle.py` next to `ORACLE_ASSET`, and have `tools/mid_scale_fixture.py` read it from there; verify `python3 tools/offline_check.py tools/generate-node-scan-fixtures.py --profile mid-scale --check` still passes
- [x] 1.2 Confirm the SF0.1 `CsvBasic-StringDateFormatter` archive URL answers HTTP 200, download it once into `.build-cache/datasets/ldbc-snb-sf0.1/archive/`, and record URL, size, and SHA-256 in a new `benchmark/harness/datasets/datasets-manifest.json`; leave SF1 unpinned (design Open Questions); verify by recomputing the hash from the cached file
- [x] 1.3 Fill the manifest's `target`, asset pins, workload file SHA-256 values (`schema.cypher`, `copy.cypher`, `build_graph.py`, q01–q30), and the D2 transformations (COPY path prefix, the six ART index statements); verify the query hashes equal `benchmark/harness/workload/checksums.json`

## 2. Offline manifest check

- [x] 2.1 Create `benchmark/harness/datasets/datasets.py` with `--check-offline`: pin completeness and format, workload checksums, companion and excluded/known-failure consistency, and the D8 refusal self-tests on synthetic temp files (page zero declaring version 48, a `.wal` sibling); verify it passes under `tools/offline_check.py` and fails when one query file's byte is changed in a scratch copy
- [x] 2.2 Register root task `checkDatasetManifest` (Exec under `tools/offline_check.py`, finite timeout) and wire it into `check`; verify `./gradlew checkDatasetManifest` passes and the offline-guard architecture check accepts it

## 3. LDBC build

- [x] 3.1 Implement `datasets.py ldbc --scale 0.1|1`: pinned download with timeouts and SHA-256 verification before extraction, `zstd` extraction to the `dynamic/` and `static/` layout, `lbug_cli` asset verification, the D2 statement sequence ending with `CHECKPOINT;` and `:quit`, the WAL/shadow leftover check, and `build-record.json`; refuse an unpinned scale before any download; verify with `--scale 1` (refuses, naming the missing pin) and a corrupted cached archive (fails, no database)
- [x] 3.2 Add `make ldbc-dataset [SCALE=0.1]` under `$(TIMEOUT)` with people-facing help text; run it once for SF0.1 and verify the database and build record land under `.build-cache/datasets/ldbc-snb-sf0.1/`, no WAL or shadow file exists, and `git status --porcelain` is clean
- [x] 3.3 Open the SF0.1 database once with `make inspect` (F0 format report) and verify it reports storage version 49 and no pending WAL; on failure follow 7.1

## 4. Native capture

- [x] 4.1 Implement `datasets.py capture --db <path>` through `tools/lbug_capi.py`: read-only open, exact query-file bytes, `lbug_value_to_string` rendering, D5 table counts from `schema.cypher`, the q05 uncapped and q11/q17/q19 full companions with declared order keys, excluded and known-failure entries from the script's lists (q30 runs on SF0.1 and is captured; q02, q12, q20 are known failures of change 47.1, maintainer decision 2026-11-01), rewriting only the SF0.1 results section and enforcing the 2 MiB guard; verify two captures on the same database produce identical manifests
- [x] 4.2 Add `make ldbc-capture DB=…`, run it on the SF0.1 database, and commit the captured manifest; verify `checkDatasetManifest` passes and every one of the 30 queries and 31 tables has an entry
- [x] 4.3 Add a table of the native row count of each SF0.1 query to this change's `design.md` under D5; verify it matches the manifest

## 5. Java compatibility check

- [x] 5.1 Add the comparator to `benchmark` main code (multiset, capped distinct against `uncapped`, ordered under the tie contract with `full`) with value rendering matching `NativeOracleTest.render`; add `benchmark/src/test` unit tests over hand-built rows covering the spec's "Limit through a tie" and "Any ten distinct rows" scenarios, a wrong row, a wrong count, and an out-of-order row; verify `./gradlew :benchmark:test`
- [x] 5.2 Add a small local JSON reader and `LdbcCompatibility` (read-only open, 1 and 4 workers by default, one line per entry and worker count, excluded and known-failure handling, continue after a failure, nonzero exit, database hashed before and after); add unit tests for argument validation, excluded-becomes-runnable, and known-failure-now-passes on a committed fixture database with a synthetic manifest; verify `./gradlew :benchmark:test`
- [x] 5.3 Register `:benchmark:ldbcCompatibility` (`JavaExec`, 30-minute timeout, `-Pdb` required, `-Pthreads` optional, not wired into `check`) and `make ldbc-compatibility DB=… [THREADS=…]`; verify that a missing `-Pdb` fails before opening anything and that `./gradlew check --dry-run` does not list the task
- [x] 5.4 Run `make ldbc-compatibility` on the SF0.1 database; verify every table count and every query passes with 1 and 4 workers except the change 47.1 known failures, which report as known, and the database is unchanged; on any storage failure follow 7.1

## 6. Hugging Face fetch

- [x] 6.1 Implement `datasets.py hf <name>`: refuse an unpinned name before network access, download with timeouts, verify size and SHA-256 per file, choose the Parquet rebuild (same build path as 3.1) or the prebuilt path (storage version 49 and no WAL or shadow file, otherwise refuse and remove the download), output under `.build-cache/datasets/hf-<name>/`; verify the refusal paths through the 2.1 self-tests and an unpinned-name run
- [x] 6.2 Query the Hub metadata API (no file download) for `ladybugdb/lsqb-sf1`; if it exists, pin its revision and per-file sizes and SHA-256 values, plus its schema source, in the manifest, otherwise leave the HF list empty and report to the maintainer; verify `checkDatasetManifest` passes
- [x] 6.3 Add `make hf-dataset NAME=…` with people-facing help; verify `make help` lists it and an unpinned name fails with a clear message (no fetch of a pinned dataset is run locally)

## 7. Findings and profiles

- [x] 7.1 For any storage failure at SF0.1 scale: stop, reduce it to a minimal fixture recipe, report it to the maintainer for a follow-up change number, and add a `knownFailure` entry with that number once assigned; do not patch storage in this change; verify `make ldbc-compatibility` reports it as a known failure
- [x] 7.2 Run `make profile-query DB=… QUERY=@benchmark/harness/workload/queries/qNN.cypher` for each runnable query, copy the `build/perf/` outputs to `.agents-memory/`, and record in `design.md` only the run's scope and any failures; verify nothing under `build/perf/` or `.agents-memory/` is tracked

## 8. Integration gates

- [x] 8.1 Regenerate `support-matrix.json` and `build-manifest.json` if their generators see the new tasks or files; verify `make support-matrix` and `make build-manifest` leave no diff beyond the intended one
- [x] 8.2 Run `git diff --check`, `timeout 600s ./gradlew checkFormat --no-daemon`, and `timeout 600s ./gradlew check --no-daemon`; verify both pass and that `check` neither downloads nor reads a dataset

## Workflow follow-up

- The maintainer commits from the host; confirm with `git status --porcelain` that the script, manifest, Java sources, tests, Makefile, and Gradle changes are all tracked and the committed tree builds on its own.
- Verify the change with `/openspec-verify-change`, then archive it and sync the `benchmark/perf-harness` delta.
