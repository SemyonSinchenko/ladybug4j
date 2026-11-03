# Tasks

Design D1–D6 fix the order: datasets first, then the load mode, then the session phases, then the
two AWS sessions and the gate. Raw output goes to `.agents-memory/104-7/` only. Numbers with their
exact scope go into design.md under a new "Session report".

## 1. Datasets (design D1, D2)

- [x] 1.1 Pin LDBC SF1. With the maintainer's approval for the one-off download, record the archive's SHA-256 and size in the manifest. Build SF1 with `datasets.py ldbc --scale 1` on an instance, capture the native row count of every node and relationship table into the manifest, and extend the offline check to require them. Verify that `./gradlew checkDatasetManifest` passes and that the build ends checkpointed with no WAL or shadow file.
- [x] 1.2 Add the pinned conversion to `datasets.py hf` and the `lsqb-sf1` manifest entry: source version 47, the `lbug_cli` asset, and native table counts. Extend the offline prebuilt self-tests with crafted headers for each refusal path: wrong source version, no conversion pinned, and counts that differ. Verify that `checkDatasetManifest` passes, and that on an instance `datasets.py hf lsqb-sf1` leaves a version 49 file whose counts match.
- [x] 1.3 Vendor the LSQB queries with their source, license, and adaptation in the workload provenance and checksums, pin them in the manifest, and capture their native results with 1 and 4 threads. Verify that the offline check passes, and fails when a capture is removed.
- [x] 1.4 Smoke both new datasets through the bench jar, one run per query at 1 worker, and record each query's status (ok, unsupported with its diagnostic, or zero rows at SF1) in design.md. Verify that every ok query's row count and order-insensitive checksum equal native's.

## 2. Load mode (design D3)

- [x] 2.1 Define the seeded client order once, with committed test vectors in the benchmark test resources. Verify that a Java test reproduces the vectors.
- [x] 2.2 Add load mode to the Java runner: client count, seed, and warm-up and measurement times; the load result document; and help text for people. Add argument tests, help and document agreement tests, and a two-client load run over the committed fixture database. Verify that `:benchmark:test` passes, including the invalid-count and mismatch paths.
- [x] 2.3 Add load mode to `native_runner.py`, with the same order from the test vectors, verification outside the timed window, verification time per client, and the load document. Verify that the native self-test reproduces the vectors, and that a two-client native load run over SF0.1 writes a document the Java document tests accept.

## 3. Session phases (design D4, D5)

- [x] 3.1 Add the "eight" and "server" placements to `session.py`, and let `attribution.py` take a database, a query list, and an added 8-worker setting. Verify with a laptop run of the attribution over SF0.1 that the 8-worker rows are produced.
- [x] 3.2 Add phase 13 (scale map) with its report script: gap to native, worker crossover, eager against interpreted, and fixed against growing parts, per dataset and query, with the drop order of D4. Verify with a shortened laptop dry run over SF0.1 and temporal tiny that every table is produced.
- [x] 3.3 Add phase 14 (server view) with its report script: throughput, p50, p95, and p99 per mix, client count, and policy for both engines, with harness-bound native cells labelled. Verify with a shortened laptop dry run over SF0.1 with 1 and 2 clients that every table is produced.

## 4. AWS sessions and gate (design D4, D6)

- [x] 4.1 Ask the maintainer for two `c7i.8xlarge` instances. Run instance A (phases 0–2, 13, closing calibration) and instance B (phases 0–2, 14, closing calibration) in parallel over this change's tree. Fetch the results, and record the calibrations, the instance and frequency facts, and both reports with their exact scope in design.md "Session report". Verify that both sessions are stable and that every reported query matches native's checksum; otherwise record the exclusions and stop if D6 says so.
- [x] 4.2 Decision gate: report the tables to the maintainer, with recommendations for the follow-ups D5 lists and for their place relative to changes 105–107. Verify that the maintainer's decision, with its date, is recorded in design.md.

## 5. Final gates

- [x] 5.1 Run `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon`, and `git diff --check`. Regenerate `support-matrix.json` and `build-manifest.json` and confirm that no entry changed status. Verify that all are green, that `git status --porcelain` shows nothing belonging to the change left untracked, and that the committed tree passes on its own.

## Workflow follow-up

- This change starts after change 104.6 is archived (done 2026-11-03).
- Archive with `/openspec-archive-change` after the decision at 4.2, syncing both deltas.
- The maintainer commits from the host and numbers any follow-up change in the order table.
