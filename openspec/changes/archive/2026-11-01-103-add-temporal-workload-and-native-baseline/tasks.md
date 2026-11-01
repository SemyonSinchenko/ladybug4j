# Tasks

## 1. Native facts at the tag

- [x] 1.1 Read CSR node-group write and checkpoint paths at `v0.22.1` (`csr_node_group.cpp`, `rel_table_data.cpp`, COPY rel batch insert) and record the adjacency order after `COPY` and after `CHECKPOINT` with `path:line-range` citations in `fixtures/native-v49/provenance/temporal-hypotheses-native-facts.md`; verify every citation resolves in `ladybug/` at the tag
- [x] 1.2 Read column chunk statistics, zone-map and scan-pruning code for relationship property columns and the planner's use of them; record whether any statistic skips edges for a window predicate, with citations, in the same file
- [x] 1.3 Verify at the tag whether `Connection::execute` returns only after the plan ran and the result is materialized (`FactorizedTable`); record it with citations; if results stream lazily, stop and escalate before D5's timed window is implemented
- [x] 1.4 Verify list-indexing base, `range` bounds, `rels(p)` property access, `all(...)` quantifier syntax, recursive-pattern predicate syntax and the default path semantic at the tag; record them with citations; confirm by running one class C draft query on the released `liblbug` at `tiny` scale (after 3.2)
- [x] 1.5 Capture with the released `liblbug` the `EXPLAIN` output of one class B and one class C workload query from their exact text (after group 4), add it to the provenance file, and write the verdict lines `Verdict H1/H2/H3: confirmed|rejected` with the facts each rests on

## 2. Checksum extension

- [x] 2.1 Add `TIMESTAMP`, `DECIMAL` (scales 0, 2 and 6) and `INTERVAL` vectors with nulls to `checksum-vectors.json` using the D6 words; generate their expected checksums with an independent stdlib script kept in `.agents-memory/`, not committed
- [x] 2.2 Make `ResultChecksumTest` run only vectors whose types are all exportable while still requiring every exportable type to be covered, and add a test that the file holds the three native-only types with nulls; verify `./gradlew :benchmark:test --tests '*ResultChecksumTest*'` passes

## 3. Generator, schema and tiny pins

- [x] 3.1 Write `benchmark/harness/temporal/schema.cypher` and `copy.cypher` per the spec schema and D2 endpoints; verify they load on the released `lbug_cli` into an empty database
- [x] 3.2 Implement `benchmark/harness/temporal/generate.py` (SplitMix64, D2 scales, shape, planted patterns, `planted.json`, CSV format); verify two runs at `tiny` and at `small` produce byte-identical files and `tiny` runs in under one second
- [x] 3.3 Add the `temporal` manifest section with scale parameters, seed, planted counts, `tiny` and `small` CSV pins and file checksums; extend `datasets.py --check-offline` to regenerate `tiny` into a temporary directory and compare pins, and add self-tests that a changed CSV and an unknown scale fail with the spec'd messages; verify `./gradlew checkDatasetManifest` passes
- [x] 3.4 Add `datasets.py temporal --scale <s>` (CSV pin verification before `lbug_cli`, `CHECKPOINT`, leftover-WAL refusal, build record) and `make temporal-dataset`; build `small` locally and verify the build record, no WAL or shadow file, the native catalog types, at least one account pair with ≥10 parallel `Transfer` edges, and a clean `git status --porcelain`

## 4. Queries

- [x] 4.1 Write class A queries (window sum and count, structuring by `date_trunc('day', …)`, velocity against `Account.createdAt`, `CASE` risk score; selectivities near 1%, 10% and 50%) and their controls; verify each prepares and runs on the released `liblbug` at `tiny` and returns no `DOUBLE` column
- [x] 4.2 Write class B queries (relay pair with time gap and amount ratio, fan-in within a window) and controls; verify as in 4.1 and that each matches at least the planted count at `tiny`
- [x] 4.3 Write the class C grid (bounds 2, 3, 4 × existence, counting, endpoint) and controls per D4 and the 1.4 facts; verify as in 4.1 and that relay-chain queries match at least the planted count at `tiny`
- [x] 4.4 Add `temporal.queries.json`, the per-class query files and `ldbc-regression.queries.json` in the change 102 format; record query metadata and checksums in the manifest and extend the offline check (control exists, no control of a control, class C grid complete, query checksums); verify the Java runner's `QueryFile` parses every file and `./gradlew checkDatasetManifest` passes

## 5. Native runner

- [x] 5.1 Extend `tools/lbug_capi.py` with the typed value getters, prepared execute, result Arrow schema read and query summary needed; implement the Python checksum (102 D6 + D6) in `native_runner.py` and a `--self-test` over all committed vectors; run the self-test from `datasets.py --check-offline` and verify it passes without loading `liblbug`
- [x] 5.2 Implement controller argument and query-file validation with the Java runner's rules and exit codes, library pin and version check, database hash and header storage version, machine facts and `--cpus` probe; verify invalid arguments exit 2 before any worker starts
- [x] 5.3 Implement the worker: cold open/prepare/first execute, warm-up stop rule, measured runs timing only the execute call, drain and checksum after the timer on every execution, mismatch detection; verify on the committed benchmark-small fixture database that a two-fork run reports two cold entries and pooled statistics
- [x] 5.4 Implement the worker timeout (kill, `timeout` status, next query runs, exit 1) and atomic document writing; verify with a deliberately slow query and a short `--fork-timeout`
- [x] 5.5 Write the result document per D5; generate `native-result-sample.json` from the benchmark-small fixture database with the runner and commit it under `benchmark/src/test/resources/...`
- [x] 5.6 Add `make native-bench` with `timeout $(BENCH_TIMEOUT)` and a `make help` line; verify `make native-bench ARGS=--help JDK_HOME=…` prints usage written for people

## 6. Result document schema in Java

- [x] 6.1 Update the benchmark runner's document tests to accept `engine` `native` with mode `native` and null JVM, code generation and C2 facts, reading `native-result-sample.json`; verify the field set equals the Java runner's documented fields and `./gradlew :benchmark:test` passes

## 7. Native compatibility capture

- [x] 7.1 Implement `datasets.py capture-temporal --db <path>` (1 and 4 threads, exact query text, `DOUBLE` refusal, thread disagreement failure, `orderFixed`) and `make temporal-capture`; run it on the local `small` database and commit `temporal.results`
- [x] 7.2 Extend the offline check: every workload query has a capture with the pinned `liblbug` identity, and a query without capture fails naming the capture command; verify with a temporary query entry that `check` fails, then remove it

## 8. Baseline report

Moved to change 104 by the maintainer on 2026-11-01. A local run on the maintainer's laptop
showed the performance cores capped near 1.3 GHz of 4.6 GHz under load, so laptop timings
are not facts. Change 104 measures the native baseline (tasks 8.1–8.4 as written here,
`medium` included) on one dedicated AWS instance. This change ships the dataset, the
workload, the native runner and the captures that run uses.

## 9. Integration

- [x] 9.1 Confirm `support-matrix.json` is unchanged in status, regenerate `build-manifest.json`, and run `timeout 600s ./gradlew checkFormat --no-daemon` and `timeout 600s ./gradlew check --no-daemon`; verify no check test loads `liblbug` or starts `lbug_cli`
- [x] 9.2 Run `git diff --check` and `git status --porcelain`, and verify nothing belonging to the change is untracked (the working tree is clean under `git diff --check`; staging and the commit are the maintainer's, from the host)

## Workflow follow-up

- Archive the change after the maintainer's review, syncing `benchmark/temporal-workload` and the `benchmark/perf-harness` delta into the main specs.
- Changes 124 and 129 read the H1 and H3 verdicts before starting.
