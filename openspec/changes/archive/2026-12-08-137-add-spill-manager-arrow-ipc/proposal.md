# Proposal

Depends on: 136-generate-hash-and-aggregate-stages (archived 2026-12-08). Spilling needs none of the
temporal changes.

Status: decisions taken by the maintainer on 2026-12-08 (see "Decisions"); the design follows them.

## Why

With a real budget, blocking state larger than memory must spill rather than fail. Today every
blocking operator fails with `LBJ-processor-memory-limit` when its state passes the query limit or
the database budget. Operator state is already off-heap, partitioned where it matters, and stored in
the Arrow-compatible execution layout, because changes 36, 43, 44 and 45 kept it so for spilling:
hash-table partitions are self-contained and releasable on their own, aggregate runs are sealed and
immutable, and sorted runs are Arrow-shaped. Arrow IPC is therefore a ready-made spill format: no
object serializer, and one reader and writer for every operator.

Upstream spills only bulk-load node groups (verified at `v0.22.1`: only
`InMemChunkedNodeGroup::setUnused` registers a group with the spiller,
`src/storage/table/chunked_node_group.cpp:745-748`, and the buffer manager claims those groups,
`src/storage/buffer_manager/buffer_manager.cpp:458-461`). Operator spilling is a disclosed Ladybug4j
addition.

## What Changes

- **Plan-aware memory planner** (design D1-D7), one per database next to the `MemoryManager`:
  - classifies every reserved byte as spillable (a registered consumer's runs), pinned (state a
    later pipeline reads), or working (bounded per worker by plan facts);
  - gives each live spillable consumer a max-min fair grant (water-filling) across queries and
    within a query, from measured bytes only, never from planner estimates;
  - a consumer at its grant seals its open run and spills its own runs; it never waits and never
    asks another operator to spill;
  - a denied reservation steals sealed, unpinned runs on its own thread (claimed by
    compare-and-set) before and during its bounded wait, so no thread waits for memory that only
    another blocked thread could free;
  - a pipeline starts only when each of its consumers can get the minimum run size;
  - a finished shared state is closed after its last dependent pipeline instead of at query end.
- **Spill files** (D8-D9): Arrow IPC streams, uncompressed, in the physical execution schema,
  written from zero-copy `ArrowBuf` views of the owners' segments and read back into governed
  owners, validated (lengths, buffer counts, offsets, validity tails, CRC32C per message) because a
  spill file is hostile input after a crash or a disk error.
- **Spill root** (D8): off unless a directory is configured; a directory per open database with a
  locked owner file, one per execution, deleted on every path; stale directories removed only when
  their lock is free; paths confined to the root; a quota (unlimited by default) and a usable-space
  check, failing with `LBJ-processor-spill-failed`.
- **Spillable owners stay out of the execution region** (D10), counted under a new region fallback
  reason, as vector-memory "Execution region exclusions and cap" already requires.
- **Options** (D11): `DatabaseOptions.withSpill`, `ClientSession.open`, the Python `Database`
  (`spill_dir`, `max_spill`), and the CLI's `--spill-dir` and `--max-spill`, which stop being
  no-ops.
- **Support metadata and diagnostics** (D12): `common` spill and memory-planner entries
  (`PARTIAL`: no operator spills until change 138); the storage placeholder `Spilling` stays until
  change 140, which removes it with the placeholder-scope item; the memory status reports spill
  figures and each query's memory classes.
- **Tests:** IPC round trips of every query type and nested form; corrupt, truncated, wrong-CRC and
  over-quota files and path escapes; cleanup on every path and shared roots; the planner and
  protocol with test consumers, including every worker denied at once, a saturated scheduler,
  several queries at a tiny budget, claims racing pins, cancellation in a wait, and the
  wrong-estimate case (an estimate far above the actual output must not cost memory); D7's
  close-once; allocation budgets of the writer and reader.

## Non-goals

- Operator spilling algorithms (changes 138–140).
- Spilling across queries: a query never spills on behalf of another.
- Compression, including ZSTD, which needs the native `zstd-jni`.
- Adaptive re-planning such as swapping join sides at run time.
- Changes to the scheduler's thread model.
- Spilling state that is not a blocking operator's: variable-length path row buffers (change 111),
  recursive-extend outboxes (change 110), client results.

## Review 2026-12-08

What the 2026-11 draft got wrong or what changed since:

- **`arrow-compression` is not pure Java.** At the pinned Arrow 19.0.0 its POM depends on
  `commons-compress` and `zstd-jni` (a native library, several MB). The distributable jar is
  12.8 MB against its 13 MiB budget (change 145), and the runtime dependency allowlist (change
  35.2) would need both artifacts.
- **The execution buffers are FFM segments under owners, not Arrow allocations.** The writer
  therefore wraps segments as `ArrowBuf` views, as `ResultStreamReader` already does, instead of
  "Arrow-owned buffers through `MessageSerializer`".
- **Execution regions (change 135.20) arrived after the draft.** Spilled bytes must return to the
  budget at once, so spillable state must stay out of the region; the main spec already says so,
  the code does not.
- **The query limit denies immediately; only the budget waits.** The draft's "a denied reservation
  asks the consumers to spill, largest first, before waiting" covered only the budget path and
  assumed the requester can make another worker's state spill synchronously, which the lock-free
  worker partitions forbid.
- **Many types arrived after the draft** (nested values 108–112, graph values 113–114, `DECIMAL`,
  `INT128`, `UINT128`, temporal types 124 and 144, `INTERVAL`). The spill schema must cover them as
  physical forms; the export conversions do not apply.
- **"Stale spill directories removed at open"** is unsafe when two processes or two databases share
  a spill root; the lock file is new.
- **Options.** `DatabaseOptions`, `ClientSession.open` and the Python `Database` have no spill
  fields; the CLI validates `--spill-dir` and `--max-spill` and logs that they have no effect (main
  spec python/cli). The draft's `--spill-dir`/`--max-spill` named only the CLI.
- **The support placeholder lives in `storage`** (`StorageContracts.SPILLING`), and
  architecture/ladybug-contracts "Placeholder scope" lists out-of-core spilling; change 140, the
  last spill change, removes that item.

## Decisions

Maintainer, 2026-12-08:
- No compression for now.
- Spilling is off unless a spill directory is configured.
- An adaptive, plan-aware memory planner fed by runtime measurements, with a fair split instead of
  first come, first served. The maintainer named two failure modes to rule out: one operator taking
  all memory and waiting for another (a deadlock seen in DataFusion's pools), and a reservation
  sized from a conservative estimate killing a query that fits (DataFusion, aggregate feeding a
  left join).

## Capabilities

### New Capabilities
- `common/spill`: the spill root and its cleanup, the file format and validation, the quota, the
  spillable-consumer protocol, and the spill error.

### Modified Capabilities
- `common/memory-manager`: the memory planner, fair grants, stealing in denied reservations, the
  pipeline-start minimum, spill options of the database, and spill figures in the memory status.
- `common/vector-memory`: the spillable region fallback is counted.
- `processor/pipeline-runtime`: finished shared states close after their last dependent pipeline;
  pipeline events reach the planner; the per-batch seal check.
- `main/client-session`: opening a session takes the spill options.
- `python/embedding` and `python/cli`: the spill options take effect.

## Impact

`common` (planner, spill manager, IPC writer and reader), `processor` (pipeline events, shared-state
release, seal checks), `main` (options, `ClientSession`, support matrix), `storage` (placeholder
removed), `python` (CLI and `Database`). No new dependency.
