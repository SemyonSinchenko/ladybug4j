# Tasks

## 1. Structure and store (design D1, D3, D4)

- [x] 1.1 Add `TemporalAdjacency` (storage): off-heap offsets, values and positions with `long` lengths, the per-node range search (lower and upper bound, inclusiveness) returning positions in ascending native order, and its unit tests (ties, nulls last, empty nodes, bounds below, inside, above and across, parallel equal values). Verify with `timeout 600s ./gradlew :storage:test --tests '*TemporalAdjacency*' --no-daemon`.
- [x] 1.2 Add the build from one read snapshot over `RelTableSource`: per bound node, committed rows, the property column through the existing decode path, a stable sort by (value, position), and validation before publication. Add cancellation checks every 4,096 bound nodes, and release on failure. Add `TemporalAdjacencyStore` and `TemporalAdjacencySlot` (unbuilt, building, resident, failed), with CAS claim, reader pins, and a `DERIVED` evictor that frees unpinned slots. Test the build over in-memory tables and the native CSR fixtures (both directions, deleted edges), cancellation mid-build (no bytes left), eviction under pressure with and without pins, two concurrent first users (one build, the other reads every edge), and memory denial. Verify with the storage tests.

## 2. Read path (design D2, D5)

- [x] 2.1 Add the optional range argument to `RelTableSource.scan`, in both the native `RelTableScanState` and the in-memory scan. Per bound node: search the range, copy positions into reused scratch, sort them ascending, then reuse the visibility, semi-mask, neighbour decode, row filter and property decode steps. Count `ADJACENCY_EDGES_SKIPPED`. Add differential tests that the range-bounded scan returns the plain scan's rows in order (design D9 data), plus an allocation-budget test (`allocation` tag) of a steady-state range-bounded scan. Verify with `:storage:test` and `:storage:allocationTest`.
- [x] 2.2 Add the run-time fallback: the extend operator (processor `ScanRelTable`) asks the store for a pinned structure per morsel, reads every edge when the answer is no, and records `adjacency=REBUILT` or `SCAN(<reason>)` per operator with `ADJACENCY_BUILD_NANOS`. Add tests for each fallback reason and for the profile text. Verify with `:processor:test`.

## 3. Planning and options (design D6, D7, D8)

- [x] 3.1 Add `TemporalAdjacencyOptions` and `DatabaseOptions.withTemporalAdjacency`: `OFF`, `AUTO` (the default) and `EAGER` with a validated `table.property` list built at open. Open the store and register it in `Database.open`, and expose it through `StorageView`. Test option validation, `OFF`, and an eager build at open. Verify with `:main:test --tests` for the new classes.
- [x] 3.2 In `PhysicalMapper.extend`, plan the structure by the D6 rule and carry the slot key and the typed bounds (literals and parameters) on the physical extend. Print `adjacency=REBUILT(<property>)` in `EXPLAIN`. Test the spec scenarios (narrow window planned, whole-range window not planned, filter-only predicate not planned, `INTERVAL` and `DOUBLE` not planned, parameter bounds planned). Run end-to-end differentials through `InMemoryQueries` and `Connection` in every code-generation mode, with 1 and 4 workers, temporal adjacency `OFF` against `AUTO`. Verify with `:processor:test` and `:main:test`.
- [x] 3.3 Add the support-matrix entry `TEMPORAL_ADJACENCY` and the engine option `adjacency.temporal` in `EngineOptions` and the runner help, with its test. Regenerate `support-matrix.json` and verify `checkSupportMatrix`, or its equivalent in `check`, passes.

## 4. Local verification

- [x] 4.1 Run the temporal workload on the local `small` dataset with `adjacency.temporal=off` and `auto`, as a correctness smoke: equal checksums for every class A query and control. Record the profile lines of a01 (edges skipped, build time) in `.agents-memory/149/`.

## 5. Spec and repository gates

- [x] 5.1 Run `timeout 120s openspec validate 149-add-rebuilt-temporal-adjacency --strict`, `git diff --check`, `timeout 600s ./gradlew checkFormat --no-daemon` and `timeout 2700s ./gradlew check --no-daemon`. Everything must pass apart from pre-existing failures (`checkDatasetManifest`), each rerun alone.

## 6. AWS gate (design D10)

- [x] 6.1 Add a kit phase, or a script under `benchmark/harness/remote/`, that runs temporal medium a01–a08 with their controls, interleaved: Ladybug4j `off`, Ladybug4j `auto` after a building warm-up, and native. Add the first-use build measurement on medium and large. Run it on one c7i.4xlarge, starting the host only when the run is queued and stopping it only after `DONE` and with no java process left. Record the numbers, the measured threshold `T` and the keep or `OFF` decision in design "Gate results". If the gate loses, change the default and the spec delta to `OFF` in this change.

## Workflow follow-up

- The maintainer commits from the host.
- Archive the change and sync the four deltas.
