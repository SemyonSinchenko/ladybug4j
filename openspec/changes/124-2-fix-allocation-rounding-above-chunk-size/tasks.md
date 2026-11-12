# Tasks

## 1. Fix

- [ ] 1.1 Make `MemorySizes.roundedAllocationBytes` delegate to Arrow's default rounding policy, and `MemoryOwner.allocate` derive its target from the serving allocator's rounding policy (design D1). Keep the strict capacity check (D2). Update the Javadoc that says "powers of two".
- [ ] 1.2 Add a size-probe test in `common` over the shared and the default allocator for 1, 3, 2^24−1, 2^24, 2^24+1, 24,250,000, 2^25 and 2^25+1 bytes. Assert that allocation succeeds, that capacity equals the reserved target, that the governor's current bytes equal the capacity, and that they return to zero after close. Verify that it fails before the fix and passes after.
- [ ] 1.3 Find every caller that pre-rounds sizes or asserts power-of-two capacities (`SortRun`, `RowBuffer`, `PackedChildSlices`, `VectorAllocators`, `FrontierRuntimeTest`, `HashTableFindOrAppendTest`) and confirm that its arithmetic and tests hold above 16 MiB.
- [ ] 1.4 Add a `graph` test: a walk-multiplicity recursive run over an in-memory node table with 1,000,000 offsets completes, and the governor's high-water mark covers the 24,250,000-byte per-node state. Verify with `:graph:test`.

## 2. Verification

- [ ] 2.1 Run the temporal control queries `c01`-`c09` on temporal `medium` locally, one run each, for correctness only. Verify that each returns native's row count and order-insensitive checksum, taken from a same-session native run.
- [ ] 2.2 Run `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 600s ./gradlew check --no-daemon` and `git diff --check`. Regenerate `support-matrix.json` and `build-manifest.json` and confirm that no entry changed status.

## 3. Archive

- [ ] 3.1 Archive with `/openspec-archive-change`, syncing both deltas. The maintainer commits from the host.

## Stale requirements (mandatory)

- [ ] S.1 Before archiving, search all main specs (`openspec/specs/**`), `openspec/README.md` and the Javadoc of the touched classes for requirements or text this change makes stale or contradicts. Update every stale requirement through a MODIFIED or REMOVED delta in this change, and list non-spec hits for the maintainer. Archiving with a known stale requirement left in the main specs is not allowed.
