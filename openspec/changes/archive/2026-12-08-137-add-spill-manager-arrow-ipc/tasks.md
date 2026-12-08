# Tasks

## 1. Spill files (design D9)

- [x] 1.1 Add `common.spill` with spill batches described at the Arrow IPC level (field nodes and buffers in IPC order) over the physical forms (fixed widths, stored `BOOL` forms, `DECIMAL` widths, 16-byte forms, `INTERNAL_ID`, `large_utf8`, list, fixed-size list, struct, map, dense union), the logical type in field metadata; verify the round trip of every physical form (`SpillFilesTest`). The adapters from operator state (`RowBuffer`, sort runs) to spill batches arrive with their first consumers in change 138.
- [x] 1.2 Add the spill writer: zero-copy `ArrowBuf` views over a run's segments, `MessageSerializer` through a `WriteChannel` over a `FileChannel`, a CRC32C per message body, and a plan-sized run descriptor (offsets, lengths, checksums); count the bytes under `CopyReason.SPILL`. Verify the file reads with Arrow's `ArrowStreamReader` (common/spill "Files are readable by Arrow").
- [x] 1.3 Add the spill reader: message metadata through `MessageSerializer.readMessage`, the body read straight into governed owners, and validation before use (lengths against the descriptor and file size, buffer counts and lengths per field, offset monotonicity and bounds, validity tails, CRC). Verify "Round trip of every type" and "Corrupt and truncated files", the latter with no lease left.
- [x] 1.4 Add allocation-budget tests (tag `allocation`) for writing and reading many same-shape batches through reused read windows: no heap array and no native allocation per steady-state batch.

## 2. Spill root (design D8)

- [x] 2.1 Add `SpillOptions` and `DatabaseOptions.withSpill`, validated at open before any database file is read; the directory is created when missing. Verify "Invalid spill directory" and "Default writes nothing".
- [x] 2.2 Add the per-database `SpillManager`: owner directory `ladybug4j-spill-<pid>-<random>` with a held `owner.lock`, `exec-<id>` subdirectories, engine-chosen file names confined to the root, and stale-owner removal at open. Verify "Two databases share a root", "No escape from the root" and "Stale directories after a crash".
- [x] 2.3 Add the quota and usable-space checks per run, the managed spill error `LBJ-processor-spill-failed` (and its `QueryExecutionException` mapping, distinct from the memory limit), and file deletion with its quota return. Verify "Over quota" and "Cleanup after failure and cancellation".

## 3. Memory planner (design D1-D5)

- [x] 3.1 Add the memory classes to the query governor's accounting (spillable, pinned, working) and to the memory status; verify "Classes add up".
- [x] 3.2 Add `SpillableConsumer`, `SpillableRun` with its compare-and-set state and pin count, and registration per query. Add test consumers with the sealed-run shape of changes 43 and 45 in the common test fixtures. Verify "Claim races pin" (many threads, seeded, under a timeout) and "Bytes return at spill".
- [x] 3.3 Add `RegionFallback.SPILLABLE` and `ArenaReason.REGION_SPILLABLE`, plus the explicit spillable flag on owner allocation; verify vector-memory "Spillable state stays outside".
- [x] 3.4 Add the `MemoryPlanner`: max-min fair grants between queries and their consumers from measured bytes, recomputed on events, borrowing and revocation. Verify "Two queries share the room", "A small consumer leaves its share to others" and "First come does not take everything".
- [x] 3.5 Add the consumer rule: at a batch boundary past its grant, seal, ask for more, else spill its own runs; never wait. Verify "Consumer stays within its grant".
- [x] 3.6 Add stealing to denied reservations, on both the query-limit path and the budget path: spill order (borrowed bytes, own query above grants, own query), seal requests, and spilling on every poll of the bounded wait. Verify "Every worker denied at once", "Saturated scheduler", "Query limit denial spills" and "No spillable memory left", all under hard test timeouts.
- [x] 3.7 Add the pipeline-start minimum (two credit chunks per consumer) with its bounded, cancellable wait; verify "Room too small at start".

## 4. Runtime integration (design D6, D7)

- [x] 4.1 Give every execution its memory plan (opened at admission, closed when production ends), call the pipeline-start minimum for spillable sinks from `Task`, and keep the grant check (`SpillableConsumer.checkGrant`) allocation-free. Verify "Steady-state batches with a consumer" with an allocation-budget test. Sinks call the check, and register and finish consumers, from change 138 on.
- [x] 4.2 Record the reader pipelines of each sink's shared state at mapping, mark states read by non-dependent pipelines, and close a finished shared state after its last dependent pipeline. Verify "Join table released after its probe" and "Close once on every path" (success, a failure inside each pipeline, cancellation inside each pipeline).
- [x] 4.3 Add the wrong-estimate test: forged statistics that estimate a million groups for an aggregate of 100 groups feeding a left join, under a budget below the estimate, with spilling on and off. Verify "Overestimated aggregate feeding a left join".

## 5. Options, Python and diagnostics (design D11, D12)

- [x] 5.1 Add the spill directory and quota arguments to `ClientSession.open`, validated with the other open options; verify client-session "Spill options are applied" and "Invalid spill options".
- [x] 5.2 Add `spill_dir` and `max_spill` to the Python `Database`, and make the CLI pass `--spill-dir`/`--max-spill` (a quota requires a directory); update the people-facing help text and remove the no-effect log line. Update `test_cli_options.py`, `test_cli_run.py` and `test_memory.py`; verify python/cli "Spill options reach the database", "Spill directory is a file" and "Quota without a directory", and python/embedding "Spill options".
- [x] 5.3 Add the counters (spilled bytes, spilled and stolen runs per consumer, borrow refusals and pipeline-start wait per query, grant recomputations) and the memory-status spill figures and per-query memory classes (`SPILL` and `QUERY` rows of the client table); verify common/spill "Counters after a spill", memory-manager "Options reported" and client-session "Spill rows". The per-operator profile metrics and the JFR spill event move to change 138, whose operators own the consumers.
- [x] 5.4 Support metadata: add the `common` `SPILL` and `MEMORY_PLANNER` entries (`PARTIAL`: no operator spills before change 138) with their ownership and architecture-map rows; keep the storage placeholder `Spilling` until change 140 and update its map row; update the `MEMORY_MANAGER`, `QUERY_EXECUTION_EXCEPTION` and `PYTHON_CLI` texts. Regenerate `support-matrix.json` and `build-manifest.json`.

## 6. Gates

- [x] 6.1 Focused tests of `common`, `processor`, `main` and `python`, then `checkFormat` and `check` on an AWS host. Record failures known on a clean HEAD (LSQB dataset pin, Python venv) as such, and rerun the known flaky tests alone. (Host C, 2026-12-08: `checkFormat` green; `check` red only on `checkDatasetManifest`, the LSQB pin that fails on a clean HEAD, and the known flaky `ResultDrainTest`, green alone; `RecursiveAllocationTest` and a Python signature test were fixed and rerun green; `pythonTest` 839 passed after `python3.14-venv` was installed on the host.)
- [x] 6.2 Smoke on AWS with spilling off: the typed medium workload and LDBC SF0.1 in interpreted and eager mode against HEAD (with D7 on, nothing else changes). Report geometric means; any regression above 5 % is analysed before archive. (Numbers and attribution in design "Smoke with spilling off"; two cells exceed 5 % and were analysed: fork-state multimodality, D7 isolated neutral.)
- [x] 6.3 `git diff --check`, `openspec validate`, and the change's design updated with the gate numbers.
