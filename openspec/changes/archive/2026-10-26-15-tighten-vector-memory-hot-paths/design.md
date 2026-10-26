# Design

## Context

See proposal.md — Why. The relevant current shape after stage 05/08:

- `MemoryOwner.createLease` retains the Arrow buffer and creates one `Arena.ofShared()` per lease; `BufferLease.close` closes that arena, then drops its Arrow reference, then decrements the owner's lease count under the owner monitor. `MemoryOwner.close` drops the root Arrow reference immediately; physical release is the accounting step when the count reaches zero.
- `MemoryGovernor` serializes `reserve`/`commitReservation`/`abandonReservation`/`releaseAllocation` on one monitor. `MemoryScope` keeps owners and leases in `ArrayList`s and unregisters with `remove(Object)`.
- `DataChunkPool` hands out fresh chunk and vector shells per borrow carrying an immutable generation checked against a volatile `PoolGuard`. That fresh-shell rule is a stage-05 requirement and stays.
- `DataChunkState` owns one reusable scratch `SelectionVector`; `SelectionVector.indexed`/`bitmask` build new owners from heap arrays; `PackedChildSlices.validate` creates two owners per batch.
- `StringMorselKernels.evaluate` compacts selected results into output rows `0..selectedCount`, runs a policy pre-pass over the selection, rescans the whole vector per batch generation to confirm ASCII, and concatenates a decision string per morsel. Every `StringKernelPolicy` matrix row is `*-unmeasured` and resolves to scalar.
- No JMH and no `ThreadMXBean` allocation tests exist.

## Goals / Non-Goals

**Goals:**
- Make the APIs stages 16, 18, 19, and 21 will loop over (batch view, selection writer and segments, primitive IDs) exist and be allocation-free in steady state.
- Remove per-batch arena churn and the global monitors from the allocation path without weakening the owner/lease contract or exact accounting.
- Put measurement infrastructure (allocation-budget helper, focused JMH) in place and use it once.

**Non-Goals:**
- Changing the fresh-shell-per-borrow rule, Arrow refcount authority, or buffer layout.
- Storage decode changes beyond updating `getId` callers (stage 16).
- Execution operators, generated stages, or a scheduler. Workers here are test-shaped.

## Decisions

### D1. One shared arena per owner, closed at physical release

`MemoryOwner` creates one `Arena.ofShared()` and one bounded segment at allocation/adoption (zero-length owners use an empty segment and no arena). Leases still take their own Arrow reference (`ArrowSegments.retain`) so Arrow refcounts stay authoritative, but share the owner's segment. Release ordering under the owner monitor:

1. `BufferLease.close`: mark closed, decrement the owner count; if the owner is closed and this was the final authority, close the owner arena; then close the lease's Arrow reference.
2. `MemoryOwner.close`: mark closed; if no authority remains, close the arena; then drop the root Arrow reference. With authority outstanding, the root reference is still dropped immediately as today (the leases' references keep the bytes alive).
3. `PublicationRetain.close` follows the same rule as (1).

The invariant is: the arena closes before the last Arrow reference that keeps the bytes alive is dropped, so no saved segment can read freed memory. This changes step order relative to today (lease Arrow reference closes after the accounting decrement), so the race tests are the main check.

Alternatives: keep per-lease arenas and pool them (arenas cannot be reopened); use `Arena.ofAuto()` (GC-driven, no deterministic invalidation, violates "cleaners are never the normal release path"); use confined arenas per owner (owners cross threads on publication). Worker-confined scratch that is never published may use `Arena.ofConfined()` through an explicit allocation variant; no such caller exists yet, so this stage only documents the rule.

### D2. Checked-lifetime mode is an execution setting on the governor

`SegmentLifetimeMode { OWNER, CHECKED_LEASE }` is a constructor argument of `MemoryGovernor` (default `OWNER`), read by owners at lease creation. `CHECKED_LEASE` keeps today's per-lease arena behavior. Tests that assert saved-segment failure after lease close construct their governor in `CHECKED_LEASE`; the ownership/race/leak/pool suites run parameterized over both modes. No system property or static switch.

`MemoryMetrics` gains arena-created and arena-closed counters so the budget tests can assert zero per batch and the lifecycle test can reconcile them.

### D3. Atomic budget plus per-worker credit

`MemoryGovernor` keeps one `AtomicLong outstanding` (reserved + committed + issued credit) and admits with a CAS loop against `limitBytes`; this replaces the monitor and makes `outstandingBytes()` a single read. Meter gauges in `MemoryMetrics` become atomics updated after admission; they are diagnostics, while `outstanding` is the limit authority.

`WorkerMemoryCredit` (one per worker scope, single-threaded, not shared) holds unused credit:

- `reserve(n)`: take from local credit if possible; otherwise CAS-acquire `max(n, chunk)` from the governor, where `chunk` is a bounded constant (initially 1 MiB, also capped at a fraction of the limit). If that fails, return all local credit, CAS-acquire exactly `n` once, and on failure throw `MemoryLimitExceededException` naming the credit outstanding in other workers.
- Release does not go through credit: physical release returns bytes to the governor directly, because the final lease of an allocation may close on any thread and credit is single-threaded. Unused credit is therefore bounded by one chunk (or the remainder of one oversized request) per worker.
- `close()`: returns all credit; worker scope close calls it on every path, including failure. Credit is created through `MemoryScope.createWorkerCredit(governor)` on a `WORKER` scope.

Allocation entry points take an optional credit; without one they go directly to the governor (CAS), so existing callers and single-threaded tests keep working. Alternative considered: CAS only, no credit. It is simpler and already removes the monitor, but every allocation then contends on one cache line under parallel workers; the credit layer is small and is what stage 19 workers will hold. If measurement shows no difference at smoke scale, the result is recorded and credit stays for stage 19.

### D4. Index-slot scope registration

Residents (owners, leases) carry an `int scopeSlot`. `MemoryScope` stores residents in a growable array with a free-slot stack; register assigns a slot, unregister nulls it and pushes the slot, both O(1) under the scope monitor. Close and leak diagnostics iterate the array. Result transfer moves residents slot by slot. Alternative: `IdentityHashMap` / `LinkedHashSet` — O(1) but allocates an entry per resident and loses nothing we need; the slot array allocates only on growth.

### D5. Double-buffered selection scratch and `SelectionWriter`

`DataChunkState` owns two scratch selections (active and spare), each with one owner sized for `capacity` 32-bit positions, which also covers `ceil(capacity/64)` bitmask words. `state.selectionWriter()` returns the state's single reusable `SelectionWriter`:

- `beginIndexed(maxCount)` / `beginBitmask()` check capacity against the row domain and return the spare's writable bounded segment (positions as LE `int`, words as LE `long`, bit offset 0).
- `publishIndexed(count)` validates ascending, unique, in-domain in one pass; `publishBitmask()` clears bits at and above the domain, popcounts the selected count, then swaps active and spare. A failed publish leaves the active selection installed.

The current selection stays readable while the writer fills the spare, so refinement from any form to any form needs no special in-place cases. Caller-installed selections (`setSelection`) are read-only inputs to the writer and never closed by it. Heap-array `SelectionVector.indexed`/`bitmask` remain and are documented as test conveniences; production callers in `common`, `processor`, and `storage` move to the writer.

Read side: `SelectionVector.positionsSegment()` and `bitmaskWords()` return read-only views (`asReadOnly()`) created once per owned buffer, with documented width, order, and bit offset. They cover the whole buffer, so reading them allocates nothing: the first `selectedCount` positions are valid, and bitmask words past the domain are zero. Bitmask storage is always whole words. `INDEXED`/`BITMASK` publication takes an explicit row domain (`beginIndexed(rowDomain, maxCount)`, `beginBitmask(rowDomain)`), and publishing sets an unflat chunk's count to the selected count. `DataChunk.selectAll(rows)` replaces per-batch `SelectionVector.all` installation by producers.

### D6. Selection cursor

`SelectionCursor` is a small reusable mutable object owned by a caller (one per operator/kernel instance). `reset(selection)` reads the form, bounds, and segment once; `next()` returns the next position or `-1`: `ALL` increments, `INDEXED` reads position `i++`, `BITMASK` keeps the current word and uses `Long.numberOfTrailingZeros` / `word & (word - 1)`. `nextPosition(from)` remains for tests and random access, documented as non-hot. Hot kernels are expected to switch on form once per batch and loop the raw segments directly; the cursor is for paths that do not specialize.

### D7. `VectorView` per batch

`ValueVector.view()` performs the closed check, the pool generation check, and the count/storage bound checks once, then returns an immutable `VectorView` record: layout, base, count, data/validity/offsets/tableId/idOffset segments (absent components are `MemorySegment.NULL`-free empty segments), validity bit offset, and `mayHaveNulls`. Static helpers on the view (`getLong(view.data(), row)` style with `LeLayouts`) give typed row access without per-row checks; the segment's own bounds checks remain and C2 can hoist them in counted loops. A view is one small object per vector per batch, part of the documented per-borrow shell constant (D9); it must not be stored beyond the batch, matching the borrow-only rules.

Writers use the same view: `ValueVector.openWriteView(from, to)` returns a view over writable segments, and the producer declares `mayHaveNulls` when publishing the count. Per-row get/set accessors keep their checks and gain Javadoc saying they are for tests and API boundaries.

Alternative: drop the volatile generation read from per-row accessors. Rejected because the per-row path must keep detecting stale borrows; moving hot loops to the view gets the same benefit without weakening the check.

### D8. `mayHaveNulls` maintenance

A plain boolean on the vector shell, set by `setNull`, by validity import when any null bit is seen (decided word-at-a-time), and by write views when the producer declares it; cleared by `resetForReuse`. When a producer publishes with the flag clear, it must have written validity bits to one (a bulk word fill helper is provided); a debug assertion in tests verifies the bits. Slices inherit the parent flag (conservative).

### D9. Allocation-budget harness and the shell constant

`AllocationBudget` is a small test helper using `com.sun.management.ThreadMXBean.getCurrentThreadAllocatedBytes()` with warmup, N measured iterations, and a per-iteration byte bound. It lives in `common`'s `testFixtures` source set (`java-test-fixtures`) so `processor` and `function` tests can use it.

Per-batch heap budget for pooled scans = the fresh borrow shells (one chunk shell and slot list, one `PooledBatch`, one vector shell plus a read and a write `VectorView` per vector), documented as `DataChunkPool.borrowShellBudgetBytes(vectors)` = 288 + 320 bytes per vector, plus zero per row. `ResultSetPool.acquireShellBudgetBytes(vectors)` adds 160 bytes for the result handle and its acquired-set entry. The constants are calibrated with escape analysis disabled (`-XX:-DoEscapeAnalysis`), the worst case: 912 B per batch for two vectors in `common`, 1,072 B through `ResultSetPool` in `processor`, and 584 B for the one-vector packed-extend loop. With escape analysis, C2 often scalar-replaces some shells and views (624 B and 784 B), but not reliably, so a constant calibrated on those figures made the gate flaky. The pool's per-borrow paths no longer copy the vector list. Measurements warm every measured loop before any measurement, because JIT transitions of a later loop otherwise inflate an earlier one. Tests assert both: per-batch bytes ≤ the constant, and per-batch bytes for 2,048-row batches equal those for 16-row batches within a small tolerance. Selection refinement and packed-slice reuse assert zero heap bytes per batch. Native allocation and arena creation are asserted from `MemoryMetrics` deltas.

### D10. Reusable packed child slices

`DataChunkState` owns reusable parent-position and prefix-offset buffers, grown geometrically through the governor on demand and retained across resets (oversized growth follows the existing pool retention policy). `PackedChildSlices` becomes a view over those buffers with a writer analogous to D5 (`begin(parentCount)`, write, `publish(childCount)` validating offsets start at zero, are monotonic, and end at the child count). The existing `validate(...)` factory from caller data remains for tests; `DataChunk.setPackedSlices(descriptor)` copies it into the state buffers and closes it. `begin` uninstalls the current slices because their buffers are rewritten, so a rejected publish leaves none installed. Publication checks use a reusable bitset for duplicate positions instead of sorting a fresh array per batch.

### D11. Primitive internal IDs

`ValueVector` gains `tableIdAt(row)` / `offsetAt(row)` and a static `copyIds(src, srcRow, dst, dstRow, count)` that bound-checks once and uses `MemorySegment.copy` on both SoA components. `getId(row)` stays as the boundary accessor. Existing execution callers (`IndexRebuilder`, `RelTableScanState`) switch to the primitive accessors; `InternalId` construction in `storage` decode is stage 16's.

### D12. String kernels

`StringMorselKernels` has two entries over a reusable `StringMorselKernels.Context` (constant, operation, policy, machine facts, metrics, selection cursor):

- `project(context, input, selection, inputFact, output)`: writes value and validity at each selected input row of a nullable Boolean output through views; the output window becomes the input row domain. The output's chunk must already carry `selection` (normally the output is a column of the input's chunk), so the output publishes the input selection unchanged; anything else is rejected.
- `filter(context, input, chunk, inputFact)`: reads the chunk's current selection and writes survivors (true and non-null) as an ascending `INDEXED` selection through the chunk's `SelectionWriter`; an unflat chunk's count follows.

The encoding fact is a batch-level input: the producer declares it (`inputFact`), and `UNKNOWN` dispatches scalar. The whole-vector `EncodingFacts` rescan and the selection pre-pass are removed. Dispatch per morsel uses facts available in O(1) or word-at-a-time: selection form and selected count, a null count via `Validity.countSetBits` over the selected extent when the input may have nulls, and the mean value length over the extent from its first and last offsets (the `ALL` window, otherwise the row domain). `StringKernelPolicy` precomputes one `Decision` per matrix row and per fixed scalar reason and offers a primitive-argument `decide`, so dispatch allocates nothing; `StringKernelMetrics.recordDecision(Decision)` stores the reference and builds the reason text only in `snapshot()`. Row counters are added once per morsel.

`Compaction.compact(source, selection, target, metrics)` in `common` is the explicit compaction path; it records `CopyReason.COMPACT` rows and bytes through `MemoryMetrics.recordCompaction(rows, bytes)`. Kernels never call it.

### D13. Focused JMH

Add `jmh-core` and `jmh-generator-annprocess` 1.37 to `libs.versions.toml`, with lockfile and `verification-metadata.xml` updates. A `ladybug4j.jmh` convention plugin adds a `jmh` source set to `common` and `function` and a `jmhSmoke` `JavaExec` task with fixed bounded options (`-f 1 -wi 2 -w 1s -i 3 -r 1s -prof gc`, `--add-modules jdk.incubator.vector`) under a Gradle task timeout. No third-party Gradle JMH plugin. `jmh` is not wired into `check`.

Cases: fixed-width sum via per-row accessor vs view (2,048 rows, with and without nulls); selection iteration (`nextPosition` vs cursor vs raw loop, three forms, sparse/dense); lease create/close in `OWNER` vs `CHECKED_LEASE`, single-threaded and with 4 threads; governor reserve/release monitor-vs-CAS-vs-credit; string `EQUALS`/`CONTAINS` scalar vs vector on a few length buckets. Results go into a "Measurements" section appended to this design with machine, JDK, options, and "smoke scope" stated, and inform `StringKernelPolicy` rows (D14).

### D14. Policy rows

Where the smoke measurement shows the vector path beats scalar by at least `MINIMUM_MARGIN_PERCENT` for a bucket on the baseline machine, that row becomes measured with the median recorded; otherwise the row stays scalar with a reason that names the measurement. Rows outside the measured buckets stay `unmeasured`. Results are smoke-scope and are labeled as such.

## Risks / Trade-offs

- [Default mode no longer detects a segment used after its own lease closes while other authority remains] → `CHECKED_LEASE` mode in tests catches it; production checks happen at view/lease boundaries; the spec states it as a contract violation.
- [Release-order change in D1 introduces a use-after-free window] → arena close happens under the owner monitor before the final Arrow reference drop; the existing concurrent-final-release race tests run in both modes, plus a new test that saves a segment and races the final close.
- [Credit strands budget in idle workers and causes spurious denials] → per-worker cap, credit returned before denial, denial message names held credit, credit returned on worker close.
- [Atomic gauges can be momentarily inconsistent with each other] → `outstanding` is the single admission authority; tests compare gauges only at quiescent points.
- [`VectorView` objects escape and outlive the batch] → views are documented borrow-only; per-row accessors still guard stale borrows; generated code rules from AGENTS.md already forbid storing segments.
- [Allocation tests are flaky across JIT states] → warmup iterations, measure many batches, compare against a calibrated constant and a row-count-independence check rather than an exact byte count; TLAB effects are averaged out by measuring per-thread totals.
- [JMH smoke numbers are noisy on laptops] → results are labeled smoke-scope and only flip a policy row when the margin holds; full evaluation remains the AWS run.
- [Double-buffered scratch doubles selection memory] → 2 × 8 KiB per chunk at the default capacity; negligible against vector data.

## Migration Plan

Internal APIs change in place; callers and tests are updated in the same change (no deprecated aliases). Order: metrics and lifetime modes (D1, D2) with tests in both modes; governor and scope (D3, D4); views, flags, and IDs (D7, D8, D11); selections and packed slices (D5, D6, D10); string kernels (D12); measurement (D9 harness lands with the first budget test, D13/D14 last). Rollback is reverting the stage commit.

## Open Questions

- Credit chunk size and per-worker cap: the smoke measurement showed no difference between admission variants, so the 1 MiB starting point stays (see Measurements); tuning waits for stage 19 worker-scale measurement. It does not affect the API or tests.

## Measurements

**Scope: smoke.** One local run of `jmhSmoke` on 2026-10-26. These numbers justify the decisions below at smoke scope only; they are not a benchmark conclusion, and the full AWS evaluation was not run.

- Machine: 13th Gen Intel Core i5-1335U laptop (12 logical CPUs), x86-64 Linux, in the dev container; `StringKernelPolicy.currentMachineFacts()` = `x86_64-linux`, JDK 25, 256-bit preferred species, matching `StringKernelPolicy.BASELINE`.
- JDK: Temurin 25.0.4.1+1.
- JMH 1.37, options `-f 1 -wi 2 -w 1s -i 3 -r 1s -prof gc` (average time, ns/op; allocation is `gc.alloc.rate.norm`, B/op). Errors are the 99.9% intervals JMH reports over three iterations and are wide; read them as orders of magnitude.
- Commands: `timeout 1500s ./gradlew :common:jmhSmoke --no-daemon` (2 min 37 s) and `timeout 1500s ./gradlew :function:jmhSmoke --no-daemon` (about 2.5 min).

### Common (`common/src/jmh`)

| Case | Score (ns/op) | Alloc (B/op) |
|---|---|---|
| `VectorViewBenchmark.perRowAccessors`, 2,048 longs, no nulls | 1,740 ± 409 | 0 |
| `VectorViewBenchmark.batchView`, no nulls | 458 ± 154 | 48 (the view) |
| `VectorViewBenchmark.perRowAccessors`, 10% nulls | 1,680 ± 234 | 0 |
| `VectorViewBenchmark.batchView`, 10% nulls | 1,449 ± 70 | 0 (scalar-replaced) |
| `LeaseLifetimeBenchmark.leaseReadClose`, `OWNER` | 121 ± 50 | 104 |
| `LeaseLifetimeBenchmark.leaseReadClose`, `CHECKED_LEASE` | 8,000 ± 6,649 | 216 |
| `LeaseLifetimeBenchmark.leaseReadCloseFourThreads`, `OWNER` | 151 ± 10 | 104 |
| `LeaseLifetimeBenchmark.leaseReadCloseFourThreads`, `CHECKED_LEASE` | 45,680 ± 160,879 | 216 |
| `GovernorAdmissionBenchmark.monitor`, 4 threads | 701 ± 2,280 | 0 |
| `GovernorAdmissionBenchmark.compareAndSet`, 4 threads | 613 ± 73 | 0 |
| `GovernorAdmissionBenchmark.credit`, 4 threads | 645 ± 439 | 0 |

Selection iteration over a 2,048-row domain (ns/op; every case allocates 0 B/op):

| Form, density | `nextPosition` | `SelectionCursor` | raw segment loop |
|---|---|---|---|
| `ALL`, 10% | 43 | 302 | 36 |
| `INDEXED`, 10% | 1,199 | 280 | 17 |
| `BITMASK`, 10% | 766 | 183 | 116 |
| `ALL`, 90% | 405 | 3,147 | 404 |
| `INDEXED`, 90% | 50,855 | 2,633 | 117 |
| `BITMASK`, 90% | 6,958 | 2,622 | 966 |

Readings:
- One shared arena per owner removes the arena cost from lease churn: about 66x cheaper single-threaded and about 300x with four threads, where per-lease shared-arena close is a cross-thread handshake. `OWNER` stays the default; `CHECKED_LEASE` is for tests.
- A batch view is about 3.8x faster than the checked per-row accessors on the all-valid path; with nulls the per-row validity read dominates both.
- `INDEXED` `nextPosition` is `O(n log n)` (50.9 µs at 90%); the cursor is linear but pays a form switch per step, so specialized kernels should loop the raw segments (17–966 ns).
- Governor admission shows no measurable difference between the monitor baseline, CAS, and credit at this scale: all paths still update the shared meter gauges. **Open question resolved:** the credit chunk stays 1 MiB (capped at a sixteenth of the limit); the credit layer stays for stage 19 workers, and its tuning waits for a worker-scale measurement.

### Function (`function/src/jmh`)

`StringKernelBenchmark`: one 2,048-row projection morsel, ASCII batch declared `ASCII`, `ALL` selection, no nulls; `EQUALS` values have the needle's length and about half equal it, `CONTAINS` values end with the needle about half the time. Improvement = (scalar − vector) / scalar.

| Shape | Scalar (ns/op) | Vector (ns/op) | Vector alloc (B/op) | Improvement |
|---|---|---|---|---|
| `EQUALS` 8 | 37,800 | 120,962 | 393,377 | −220% |
| `EQUALS` 20 | 51,911 | 158,883 | 393,377 | −206% |
| `EQUALS` 32 | 59,268 | 34,526 | 160 | +41.7% |
| `EQUALS` 40 | 63,559 | 81,319 | 200,801 | −27.9% |
| `EQUALS` 100 | 123,386 | 72,032 | 191,393 | +41.6% |
| `EQUALS` 128 | 138,451 | 45,637 | 160 | +67.0% |
| `CONTAINS` 8 / 3 | 34,142 | 88,067 | 508,177 | −158% |
| `CONTAINS` 32 / 3 | 129,273 | 148,484 | 865,057 | −14.9% |
| `CONTAINS` 32 / 20 | 78,903 | 185,738 | 616,417 | −135% |
| `CONTAINS` 128 / 3 | 427,153 | 448,957 | 2,446,339 | −5.1% |
| `CONTAINS` 128 / 20 | 415,972 | 782,306 | 2,204,774 | −88.1% |

The scalar path allocates 160–163 B per morsel (views and the write token) in every shape. The vector kernels allocate per row whenever a masked load with a variable `indexInRange` mask or a mask comparison runs, which on this JDK is every `CONTAINS` row and every `EQUALS` row whose length is not a multiple of the 32-byte vector; those Vector API calls are not intrinsified and fall back to allocating implementations.

### Policy rows (D14)

Measured rows are the `ALL`, null-free buckets above; each carries its median improvement (median over the bucket's measured lengths) and a note naming the measurement, under the id suffix `-smoke-20261026`:

| Row | Median | Decision |
|---|---|---|
| `equals-h0-n1-all-null0` | −220% | scalar: margin not met |
| `equals-h1-n2-all-null0` | −27.9% (20, 32, 40) | scalar: margin not met |
| `equals-h2-n2-all-null0` | +54.3% (100, 128) | scalar, pinned: the vector path allocates per row at lengths that are not multiples of the vector width, which the hot-path rules forbid |
| `contains-h0-n1-all-null0` | −158% | scalar: margin not met |
| `contains-h1-n1-all-null0` | −14.9% | scalar: margin not met |
| `contains-h1-n2-all-null0` | −135% | scalar: margin not met |
| `contains-h2-n1-all-null0` | −5.1% | scalar: margin not met |
| `contains-h2-n2-all-null0` | −88.1% | scalar: margin not met |

Every other row (all `BITMASK` rows, all null-bearing rows, and the remaining length buckets) stays `-unmeasured` with the note "not measured": no measurement in this stage applies to it. Enabling any vector row first needs allocation-free masked tails in `AsciiVectorKernels` (for example whole-vector loads inside a padded or bounds-checked region and lane-mask arithmetic on `toLong()` instead of masked loads and `VectorMask.equals`), which is a kernel change outside this stage.

## Validation scope

Run: focused module tests, `timeout 300s ./gradlew checkFormat --no-daemon`, `timeout 300s ./gradlew check --no-daemon`, `git diff --check`, `openspec validate --strict`, and the two bounded `jmhSmoke` runs above. Intentionally not run: the full AWS benchmark matrix, multi-fork or long-iteration JMH campaigns, and long soak or class-loader churn runs. The allocation-budget tests are the regression gate for the hot-path budgets; the JMH numbers are smoke scope.
