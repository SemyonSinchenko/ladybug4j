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
- **Support:** architecture/ladybug-contracts "Placeholder scope" drops out-of-core spilling, and
  the `common` spill support entry becomes `IMPLEMENTED`.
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

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `processor/id-hash-join`: partitioned spilling of build and probe; "Build state memory
  accounting" changes from failing to spilling when a spill directory is configured.
- `architecture/ladybug-contracts`: "Placeholder scope" no longer lists out-of-core spilling.

## Impact

`processor` (join build, probe, hash table), support metadata of `HASH_JOIN` and the spill entry.
