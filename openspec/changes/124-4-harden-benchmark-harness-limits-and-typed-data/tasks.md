# Tasks

## 1. Per-query limit: unlimited default, runner option (design D1)

- [ ] 1.0 Set `Limits.DEFAULT_QUERY_MEMORY_BYTES` to `Long.MAX_VALUE` (approved by the maintainer on 2026-11-12), update `contract.sha256` and `LimitsTest`, and update the `DatabaseOptions` Javadoc. Find every test that relies on the 4 GiB default and make it set its limit explicitly. Verify that `MemoryStatus.queryLimitBytes` equals the budget under default options.

- [ ] 1.1 Add `--query-memory-limit <size>` to `RunnerOptions` (parse like `--memory-budget`; invalid values exit 2), carry it in `WorkerSpec` and `LoadSpec`, and apply `withQueryMemoryLimitBytes` in `BenchmarkWorker` and `LoadWorker`. Record it in the result document's engine options, and update the help and the document tests.
- [ ] 1.2 Add a worker test: with a 1 GiB budget and a 512 MiB limit, `MemoryStatus.queryLimitBytes` is 512 MiB; with a 4 GiB budget and an 8 GiB limit, it is 4 GiB.
- [ ] 1.3 Pass `--query-memory-limit` with `--memory-budget` in `checkpoint.py` (the LSQB q3 cell).

## 2. Typed data (design D2, D3)

- [ ] 2.1 Make the generator write `0.000` (and `0.000000`) instead of negative zero, and make the `group` shape over FLOAT and DOUBLE columns use `min` and `max`. Regenerate the query files and pins (`make types-queries`). Verify that the offline check passes, and that no CSV field at `tiny` or `small` is a negative zero.
- [ ] 2.2 Add the `-0.0` window test in `processor` order-by tests: one worker, more than the trim threshold of negative keys, and one `-0.0` after the first trim, for FLOAT and DOUBLE. Assert that top-k equals the full sort's window, that row 0 is `-0.0`, and that the boundary filter rejected rows.

## 3. Report and phases

- [ ] 3.1 Add a test of `checkpoint.py report` over a small fixture results tree, including a list-valued JSON file and a missing pair. Assert every table it can build.
- [ ] 3.2 Run native temporal cells only over the queries the same session's coverage found runnable.

## 4. Gates and archive

- [ ] 4.1 Run `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon` and `git diff --check`. Regenerate `support-matrix.json` and `build-manifest.json` and confirm that no entry changed status.
- [ ] 4.2 Archive with `/openspec-archive-change`. The maintainer commits from the host.

## Stale requirements (mandatory)

- [ ] S.1 Before archiving, search all main specs (`openspec/specs/**`), `openspec/README.md` and the Javadoc of the touched classes for requirements or text this change makes stale or contradicts. Update every stale requirement through a MODIFIED or REMOVED delta in this change, and list non-spec hits for the maintainer. Archiving with a known stale requirement left in the main specs is not allowed.
