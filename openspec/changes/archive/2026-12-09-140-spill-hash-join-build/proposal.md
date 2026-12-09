# Proposal

Depends on: 139-spill-order-by.

Status: draft, refreshed on 2026-12-08 against the tree after change 136 (see "Review 2026-12-08").

## Why

A hash join's build side can exceed the budget. Today the build fails with
`LBJ-processor-memory-limit` (id-hash-join "Build state memory accounting", which already says "until
partition-wise spilling is implemented for the join"). Every hash join is keyed on node internal IDs
(id-hash-join "Supported hash join shape") and builds on the shared hash table, whose worker
partitions are chosen by fixed hash bits and are releasable on their own.

## What Changes

- **Build side:** past its grant (change 137), at a batch boundary, a build worker spills its
  largest partitions as Arrow IPC runs and marks those partitions spilled for the whole join; later
  build rows of a spilled partition go straight to its spill file.
- **Finalize (hybrid hash join):** finalize keeps in memory only the partitions that fit the room
  measured at the probe pipeline's start, next to that pipeline's working minimum, and spills the
  rest; the kept table is pinned during the probe and released after it (change 137 design D7).
  The decision uses measured partition bytes, never the planner's build estimate.
- **Probe side:** a probe tuple whose key hashes into a spilled partition is written to that
  partition's probe spill file instead of being probed. Probe tuples are factorized; the probe spill
  stores the flat key and the probe chunk's payload in its factorized form (unflat groups as Arrow
  lists, multiplicity as a weight), so no factorized data is flattened to spill it.
- **Partition pass:** after the in-memory partitions are probed, each spilled partition is read
  back, finalized (direct or chained, as today) and probed with its spilled probe tuples, one
  partition at a time. A partition that still does not fit is repartitioned on further hash bits,
  bounded as in change 138.
- **Join types:** the same scheme covers every join on the hash-table core: inner, left
  (`OPTIONAL MATCH`, change 116), mark and count (`EXISTS` and `COUNT` subqueries, change 117), with
  their null-extension, mark and count semantics unchanged: a left, mark or count probe tuple whose
  partition is spilled is decided only when its partition is probed.
- **SIP:** semi masks are produced by semi-masker operators that pass their input through, not from
  the join table (id-hash-join "Semi masker produces node masks"), so spilling the build does not
  change them; a test checks that SIP plans return the same results with spilling.
- **Support:** the `common` memory planner and spillable consumer entries become `IMPLEMENTED`.
  After the split, architecture/ladybug-contracts "Placeholder scope" and the storage `Spilling`
  placeholder keep out-of-core spilling until the follow-up change makes root-pipeline joins spill
  (design D9).
- **Tests:** identical results with tiny limits for inner, left, mark and count joins; multi-key
  joins; skewed keys; empty partitions; factorized probe payloads; SIP in both directions;
  cancellation and failure during build spill, probe spill and the partition pass; no spill file or
  leak left on any path.

## Non-goals

Joins on keys other than node internal IDs (still rejected at mapping). Spilling the
variable-length path output row buffer (change 111) or recursive-extend state (change 110).

## Review 2026-12-08

- The draft's non-goal "Join types other than INNER (changes 116 and 117)" contradicted its own
  bullet that covers left, mark and count joins; those joins exist now, so they are in scope.
- The draft's SIP bullet ("the mask is built from the full key set") assumed the build table
  produces the mask; semi-masker operators produce it, independent of the table.
- The draft did not say how factorized probe tuples are spilled; the invariant against hidden
  flattening requires their factorized form.
- The draft's "Generated variants" bullet: the generated build and probe stages of change 136 are
  key-hash stages without state, so they need spill differential tests only.
- Change 104.7 cites this change by its number at the time, 141, for making the left, mark and
  count joins spill.

## Review 2026-12-09 (before implementation; open question for the maintainer)

Changes 138 and 139 are implemented: a spillable hash-table run (`HashTableRun`, a worker's sealed
chunks of one partition with their string store), Arrow IPC spill forms of row buffers and nested
trees, spillable scopes, and the grant-protocol fixes of 138 design D9. The build side of this change
can reuse them almost unchanged: build partitions are worker partitions of the same `HashTable`, and
a partition chosen to stay out of memory at finalize is a list of runs, as in 138.

The probe side is the open question. The draft writes "a probe tuple whose key hashes into a spilled
partition ... to that partition's probe spill file" and later probes it again. The probe is in the
middle of a pipeline: the operators above it read every chunk of the probe's input result set that
is in scope, with their selections and the result-set multiplicity. Replaying a spilled probe tuple
therefore means saving and restoring that whole factorized input state, for the unflat-key
first-match shape and the flat-key chain walk, in four join modes. The draft does not settle how.

Options:

- **A. Spill probe input states.** Write the probe's in-scope chunks per spilled partition (flat
  vectors as values, unflat groups as Arrow lists, multiplicity as a weight, using the 138 spill
  forms), and after the in-memory probe, read each partition's states back into the probe's input
  chunks and run the probe and the operators above it over them. General, but it restores
  arbitrary chunk layouts mid-pipeline and adds a replay path to `HashJoinProbe`'s two shapes.
- **B. Re-run the probe pipeline per spilled partition group (grace join by rescan).** Keep no probe
  spill files: after the in-memory probe pass, re-execute the probe pipeline once per group of
  spilled partitions that fits in memory, its probe keeping only tuples of that group. Storage scans
  are deterministic within a snapshot, so the rerun sees the same input. This needs the runtime to
  re-execute a pipeline, which today only the iterative sink does, and a probe pipeline with a
  non-repeatable source (a result of an earlier pipeline that is already released) would need that
  source kept.
- **C. Build side only.** Spill build partitions while building, then read every partition back at
  finalize and fail with the managed memory error when the table does not fit. This removes only the
  failure while building, not a table larger than memory, and does not meet the draft's goal.

Recommendation: B for joins whose probe side is a storage scan or an extend chain over storage (the
common case), with A deferred. B keeps factorized data out of spill files, reuses the in-memory
probe unchanged with a partition filter, and its cost is one more read of the probe side per
partition group. It needs a decision because it adds pipeline re-execution to the runtime.

Decision (maintainer, 2026-12-09): option B.

Scope check after the decision: option B needs each pass to rebuild the probe pipeline's source and
middle operators while its sink keeps its state, with a barrier between passes, in both `Task` and
`StreamingTask` (the root pipeline, which parks and resumes workers). Decision (maintainer, 2026-12-09): split. This change covers the build side (partition runs
reusing change 138's `HashTableRun`, extended to chain links and list payload groups), the hybrid
finalize from measured partition bytes, the probe's partition filter (null keys in pass 0; inner,
left, mark and count joins each decide a probe tuple once), and pass re-execution in `Task` only. A
join whose probe is in the root pipeline reads its whole table back at finalize and fails with the
managed memory error when it does not fit. Pass re-execution in `StreamingTask` is a follow-up change
right after this one; the maintainer assigns its number.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `processor/id-hash-join`: partitioned spilling of build and probe; "Build state memory
  accounting" changes from failing to spilling when a spill directory is configured.
- `processor/pipeline-runtime`: a task re-executes its pipeline per join pass.

## Impact

`processor` (join build, probe, hash table), support metadata of `HASH_JOIN` and the spill entry.
