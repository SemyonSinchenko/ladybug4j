# Design

## Context

See `proposal.md` (Why) for the motivation. Current state that shapes the approach:

- `storage/PageFile` owns the database's single read-only `NativeFile` descriptor (`pread`, no
  `FileChannel`, survives interrupts). `PageFile.open` runs `PendingWalArtifacts.requireClean`
  before the descriptor opens. `PageFile.acquireReadSnapshot()` repeats that check once and returns
  the `ReadSnapshot` token.
- Snapshots are acquired in three places: `transaction/ReadOnlyTransaction` (every query),
  `Database.open` (index-store open), and `PlannerStatisticsCollector.relGroup`. Lazy index loads run
  inside the snapshot the store was opened with, without a further check (`IndexStore.open` Javadoc).
- Root result batches reach the consumer through `processor/ResultHandOff.offer`, called only from
  `ResultCollector`'s root local state (`run()` re-offers a held batch; `publish(boolean)` offers a
  new one). End-of-stream is decided once, on the thread that ends production, in
  `StreamingTask.endProduction` (`handOff.decide(failure)`).
- `common/contract/Limits.java` is human-owned (`contract/HUMAN_OWNED`), so a new limit cannot go there
  without the maintainer.

**Corrected premise.** The proposal states that in `v0.21.1` main-file pages change only during a
checkpoint. That is not quite true: `v0.21.1` also writes optimistically allocated pages into the
data file during a transaction, before its commit and before any checkpoint
(`storage/optimistic_allocator.cpp`; `storage/database_header.cpp:129`, "It is possible we
optimistically write to the database file before the first checkpoint"). Those pages are free in the
checkpointed state Ladybug4j reads, so they cannot produce a mixed view. They do change the file's
modification time, and often its size. The fingerprint therefore marks the database stale on such a
write too. That is a spurious refusal, never a wrong result. The specs already describe "any change
to the file", not "a checkpoint", so they need no change. The support-matrix scope and the native
compatibility record state this.

## Goals / Non-Goals

**Goals:**

- One fingerprint mechanism, owned by the object that owns the file handle, used at open, at
  snapshot acquisition, at root publication, and before lazily built state is published.
- Per-batch validation cost is a bounded, measured constant: no per-row work and no native allocation.
- Deterministic tests for every spec scenario without native binaries and without timing races.

**Non-Goals:**

- Distinguishing a checkpoint from an optimistic transaction write (see above). Both mark the
  database stale.
- Detecting changes between validation points earlier than the next validation point. Workers do not
  poll the file while they scan.
- Validating non-root pipelines separately. Their output reaches the client only through root
  batches, and every root validation comes after them.

## Decisions

### D1. The fingerprint lives in `PageFile`

`PageFile` already owns the one handle, the path, and the snapshot gate, so it owns the baseline and
the stale state too. A small immutable record `CheckpointFingerprint` holds the attribute components
(file key, size, modification time in nanoseconds). The baseline header page is a `byte[4096]` held
by `PageFile` and never exposed.

`PageFile` gains:

- `requireUnchanged(byte[] headerScratch)`. It throws `DatabaseChangedException` and marks the file
  stale on a mismatch.
- `requireNotStale()`.
- a delegating `ReadSnapshot.requireUnchanged(byte[])`, so processor and index code validate through
  the token they already hold.

Alternative considered: a separate `Database`-level validator object. Rejected because it would need
the handle and the path that `PageFile` already encapsulates, and storage-level callers (index store,
statistics) do not see `Database`.

### D2. Attributes from the path, header through the handle

- Attributes come from `Files.readAttributes(path, BasicFileAttributes.class)`. On Linux,
  `fileKey()` carries device and inode, and `lastModifiedTime()` has nanosecond resolution.
- The header page is read with the existing positioned `pread` of the shared `NativeFile` into the
  caller's scratch, and compared with `Arrays.equals` over the whole page.

The path stat is what detects a rename over the path: an `fstat` of our own descriptor would keep
reporting the old inode.

Alternative considered: `stat(2)` through FFM into a reused struct, to avoid the few heap objects of
`readAttributes`. Rejected for now, because it adds `struct stat` layout code for x86-64. D7 measures
the allocation; if it ever matters, this alternative replaces only the attribute read.

### D3. Open sequence and the racy window

The racy-window constant lives in `CheckpointFingerprint`, next to its only use, as a private
constant, not in `Limits` (see Context).

`PageFile.open`:

1. platform gate;
2. `requireClean`;
3. **stat₀** of the path.
4. If the baseline is racy (`mtime > now − R`), sleep until `now ≥ mtime + R`, for at most `R`. Then
   take **stat₁**. If stat₁ ≠ stat₀, fail with `LBJ-storage-database-changed`, because the file is
   being written. Otherwise stat₁ becomes the attribute baseline.
5. Open the descriptor and read the header page into the baseline.

`Database.open` then reads the catalog, metadata, tables, and index store as today, and calls
`requireUnchanged` as its last step before it creates the scheduler. A mismatch goes through the
existing failure cleanup.

Why it works: all content reads happen after the baseline was taken at a time at least `R` past the
file's mtime. Any write after that instant gets a timestamp tick later than the baseline mtime, so
the mtime component changes. A write before the baseline is simply part of the state we read.

Taking stat before the descriptor opens means that a rename between the stat and `open(2)` gives a
baseline identity that differs from what the path later reports. That fails safe: the database is
marked stale and never misread.

**The value of `R`:** 100 ms, or 2 s when the baseline mtime has a zero sub-second part.

- Linux local filesystems stamp mtime from the coarse kernel clock, whose granularity is one tick
  (≤ 10 ms at `HZ=100`). Multigrain timestamps (Linux ≥ 6.13) make it finer once the mtime was
  queried. 100 ms covers a tick with a wide margin.
- A whole-second mtime suggests a filesystem with second-granularity timestamps (2 s for FAT), so the
  window widens there. A fresh file on a nanosecond filesystem hits this case with probability
  ~10⁻⁹, at a cost of one 2 s wait.

If the mtime lies more than `R` in the future (clock skew), the capped wait cannot make the baseline
non-racy, and open proceeds. Any write before the wall clock reaches that mtime stamps a different
time, so the residual risk is a write landing exactly on the skewed tick. The support-matrix scope
states it.

Cost: a quiescent database written within the last 100 ms opens up to 100 ms later. Tests that copy
fixtures with plain `Files.copy` (7 test classes today) pay this per open. That is acceptable, so
test helpers are left as they are.

Interrupts during the wait: open has no cancellation diagnostic. So the wait is a
`LockSupport.parkNanos` loop that does not end early on an interrupt but keeps the interrupt status
set, as the page-read path does. The loop is bounded by `R`, so it cannot hang.

### D4. Stale state

- `PageFile` holds `volatile DatabaseChangedException stale`. The first mismatch sets it once,
  under the file's monitor, and later mismatches keep the first.
- `requireNotStale()` is one volatile read. It runs at acquisition, at every validation, and at the
  start of lazy loads and statistics collection.
- Nothing ever clears it. `close()` is unaffected.
- `DatabaseChangedException` extends `RuntimeException`, not `FormatException`. So per the
  `storage/indexes` lifetime rule, an index slot whose load failed this way stays retryable, and its
  retry then fails on the stale check.

### D5. Validation points

- **Snapshot acquisition** (`PageFile.acquireReadSnapshot`): the stale check first, then the
  fingerprint, then `requireClean`. A changed file plus a WAL therefore reports the change and marks
  the database stale. The user must reopen in either case, and the reopen reports the artifact.
- **Root batch.** In `ResultCollector`'s `publish`, the batch is validated before it is moved to
  `held`. On a mismatch it stays in `batch`, so the local state's existing close path releases it,
  and the exception takes the existing first-error path: `QueryExecutionException.failed`,
  hand-off failure, untaken batches released. A held batch that is re-offered after a park is not
  validated again: it was validated after all of its reads, and passing then proves those reads saw
  the baseline.
- **End-of-stream.** In `StreamingTask.endProduction`, after the finalize loop and only when
  `failure == null`, the ending thread validates. A mismatch becomes the failure that is passed to
  `handOff.decide`. This covers zero-row results. The ending thread observes every worker's finish
  through the hand-off lock, so every read of the pipeline happens before the validation.
- **Lazy index load/rebuild.** The stale check at load start; validation after the last read and
  before the slot publishes the index. A failed rebuild closes its `DERIVED` buffers through the
  existing failure path.
- **Statistics.** The stale check at collection start; validation after the last table of the
  collection call and before anything is cached.
- **Open.** As in D3.

Scratch: each root `ResultCollector` local state allocates one `byte[4096]` header scratch when the
worker starts (setup allocation, bounded by the worker count). The other points run at most once per
query or load, and allocate their own scratch.

### D6. Diagnostic, support entry, profile

- `StorageContracts.CHECKPOINT_DETECTION`: `implemented("storage", "CheckpointFingerprint",
  "LBJ-storage-database-changed", …)`. Its scope text covers:
  - the guarantee;
  - the racy-window bound and the clock-skew residual;
  - the spurious stale on optimistic native writes;
  - same-process `liblbug` and attribute-caching network filesystems as unsupported.
- `support-matrix.json` is regenerated from it.
- `DatabaseChangedException` carries the path and an `EnumSet` of a local `Component` enum
  (`IDENTITY`, `SIZE`, `MODIFIED_TIME`, `HEADER`). The message is built on the failure path only.
- `main/client/ClientErrors` gets a pattern-switch case for it.
- `QueryProfile.Metric` gains `FINGERPRINT_VALIDATIONS` and `FINGERPRINT_MISMATCHES`, attributed to
  the root collector's operator ID:
  - the acquisition validation is added once at execution start;
  - batch validations are counted in the worker-local profile and merged as today;
  - the end-of-stream validation is counted on the ending thread before the profile is complete.

### D7. Validation cost, measured

Per published batch, validation costs:

- one volatile read;
- one `readAttributes` (one `stat` syscall plus a few heap objects);
- one 4 KiB `pread`;
- one 4 KiB compare.

A result batch holds up to `RESULT_BATCH_ROWS` rows, so the cost is amortized per batch.

Two measurements, recorded in `measurements.md` in this change directory:

- the allocation-budget test (`ThreadMXBean`), which fixes the documented per-batch object constant;
- a JMH `smoke` run with the GC profiler on the streaming smoke case, with and without validation.

Decision rule: if per-batch validation adds more than 2% to time per operation on that case, the
header read is dropped from per-batch validation. It stays at acquisition, at end-of-stream, and in
open/lazy-load validation. The spec allows that, because the mtime and size components still run per
batch.

### D8. Test seams

Most scenarios are deterministic without seams:

- tests write to a temp copy of a fixture through a `FileChannel` opened for writing on the copy,
  never on a committed fixture;
- they restore mtime with `Files.setLastModifiedTime`;
- they replace by `Files.move(ATOMIC_MOVE)`;
- they truncate or extend with `FileChannel.truncate` or a write at the end;
- mid-stream cases rewrite after the consumer takes the first batch, while workers are parked on the
  full hand-off.

"During open", "during a rebuild", and "during statistics collection" need the rewrite at an exact
point. For these, the package-private overloads `Database.open`, `IndexStore.open`, and the
`PlannerStatisticsCollector` constructor take a `Runnable` that runs after the last read and before
validation. Production passes a no-op.

The "no lock" scenario reads `/proc/locks` and checks that no line names the data file's inode.

The native compatibility run (`lbug_cli` `v0.21.1` release asset) is a manual script under this
change directory, run once outside `check`. It also records whether a native commit *without*
checkpoint changed the main file (the optimistic-write case).

## Risks / Trade-offs

- **[Spurious stale]** Optimistic native writes, `touch`, backup tools that rewrite atime/mtime, or
  copying the file in place all mark the database stale. → It always fails safe. The diagnostic names
  the components, and the user reopens.
- **[Racy window too small on an exotic filesystem]** A filesystem with mtime granularity coarser
  than `R` and sub-second fractions could hide a write in the baseline tick. → Network filesystems and
  similar setups are declared unsupported in the matrix scope. The 2 s widening covers
  whole-second filesystems.
- **[Clock steps]** An NTP step backwards between the baseline and a write could stamp a write with
  exactly the baseline mtime. → Vanishingly unlikely, since it needs a nanosecond-exact collision;
  stated as residual.
- **[Header compare per batch]** A 4 KiB `pread` per batch can show up for tiny batches. → D7
  measures it and drops it from per-batch validation if it costs more than 2%.
- **[Open latency]** Up to 100 ms (2 s on whole-second filesystems) when a file was just written. →
  Bounded, and only for very fresh files.
- **[Detection latency]** A change is noticed only at the next validation point. A long-running
  morsel can read mixed pages for a while before the batch is rejected. → The rejected batch is never
  published. Workers waste work but never return it.

## Migration Plan

None. Read-only library; no persisted state.

## Open Questions

None that change specs or tasks. The maintainer may later move the racy-window constant into
`Limits`. That move is a contract change outside this change.
