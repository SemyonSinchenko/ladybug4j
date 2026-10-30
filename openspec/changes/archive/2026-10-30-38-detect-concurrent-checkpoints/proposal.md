# Proposal

Depends on: 37-stream-results-via-arrow-stream.

## Why

A native read-write process can open a database, commit to it and checkpoint it while
Ladybug4j is reading it. A checkpoint rewrites pages of the main file in place. A
Ladybug4j query that overlaps it can decode a mix of old and new pages. A query that
starts after it uses the catalog, metadata, page cache, rebuilt indexes and statistics
loaded at open. All of these describe the old file.

Ladybug4j today checks for WAL, frozen-WAL and shadow files at open and once per read
snapshot (`storage/PendingWalArtifacts.java`, `storage/PageFile.java:111`). That misses
two cases:

- a checkpoint that runs during a query;
- a commit, checkpoint and cleanup that all finish between two snapshots, after which no
  artifact is left to see.

The obvious fix would be the DuckDB model: readers hold a shared lock on the main file
and writers an exclusive one. Pinned Ladybug moved away from that on purpose:

- Kuzu used to lock the main file in both modes (`a3a2ded9c`, "Remove lock file", July
  2025).
- Ladybug `05d6f0f2a` (March 2026, before `v0.21.1`) removed the reader lock: "skip file
  lock … when readOnly=true, allowing --readonly processes to open the DB concurrently
  with an active writer/checkpoint".

In `v0.21.1`:

- a read-write process holds an exclusive whole-file `F_WRLCK` on the main file for its
  lifetime (`storage_manager.cpp` `initDataFileHandle`, `local_file_system.cpp`
  `openFile`);
- a read-only process takes no lock on the main file. It takes shared locks on the
  checkpoint sidecar files only while it replays the WAL at open (`wal_replayer.cpp`
  `tryAcquireReadOnlyCheckpointLock`).

A Ladybug4j lock held for the life of a `Database` would lock native writers out, which
upstream no longer does to its own readers. So this change does not lock. It detects
when the file has changed and refuses to serve a mixed view.

The detection rests on two facts about `v0.21.1`:

- main-file pages change only during a checkpoint (`checkpointer.cpp`
  `writeCheckpoint`, `finishCheckpoint`). Committed transactions only append to the WAL;
- a checkpoint ends by writing a new database header and applying the shadow pages to
  the main file.

## What Changes

- **Checkpoint fingerprint.**
  - At open, before the header is read, Ladybug4j records a fingerprint of the main
    file:
    - file identity (device and inode, through the file key);
    - size;
    - last-modified time;
    - the bytes of the header page.
  - Open records the fingerprint again after the catalog, metadata and open-time
    validation reads. Open refuses if the two differ.
  - Header bytes are read through the database's single file handle.
- **Validation points.** The current fingerprint is compared with the open-time one:
  - at every read-snapshot acquisition, together with the existing pending-artifact
    check;
  - before each root result batch is published to the hand-off, and before
    end-of-stream is published. This happens on the publishing thread, after every read
    that contributed to the batch. So a batch that may contain a mixed view never
    reaches the consumer;
  - before derived state built from file bytes after open is published. That covers
    lazily loaded or rebuilt indexes and lazily collected planner statistics.
- **A changed database is stale for good.** The first mismatch marks the `Database`
  stale:
  - the running query fails at that validation point with a new stable diagnostic,
    `LBJ-storage-database-changed`;
  - its untaken batches are released, and batches already taken stay valid, as with any
    other mid-stream error;
  - every later snapshot acquisition fails with the same diagnostic. The user has to
    reopen.
  - There is no retry and no in-place reload. Both would hide a semantic change behind
    a query that seemed to succeed.
- **Guarantee, stated in the support matrix.** Every result Ladybug4j returns is a
  consistent view of one checkpointed state of the main file. That state is the one
  Ladybug4j opened.
  - A native writer may open, commit and checkpoint at any time. Ladybug4j never blocks
    it.
  - The pending-artifact policy is unchanged: a WAL, frozen WAL or shadow file present at
    snapshot acquisition still refuses. A query already running when a WAL appears keeps
    running, because the main file has not changed.
- **No locks, no sidecars.**
  - Ladybug4j takes no lock on the main file.
  - Ladybug4j does not inspect or lock `<db>.checkpoint.intent.lock` or
    `<db>.checkpoint.apply.lock`. A checkpoint changes the main file only after the WAL
    has rotated to the frozen WAL (or, without a WAL, through the shadow file and
    header). The fingerprint and the existing artifact check already cover both, and a
    sidecar left behind by a crash would otherwise block reads for no reason.
  - The read-only invariant stands: no file is created, written, locked or deleted.
- **Diagnostics and accounting.** The new diagnostic names the fingerprint component
  that changed: identity, size, modification time or header. The execution profile
  counts validations run and mismatches.
- **Tests (no native binary in `check`):**
  - in-place rewrite of a page during a streaming query: the next publication fails, the
    database is stale, and the next query refuses;
  - rewrite between two queries with no artifact left: the next snapshot refuses;
  - file replaced by rename (identity change) and by truncation or extension (size
    change);
  - header-only change with the modification time restored (header component);
  - rewrite during open, between the two open-time fingerprints;
  - a zero-row query sees the change before end-of-stream;
  - a lazy index rebuild or statistics collection that overlaps a rewrite is not
    published, and the database is stale;
  - taken batches stay valid after the failure, and pins and leases return to their
    baselines;
  - an allocation-budget test: validation adds at most a small documented constant of
    objects per published batch, and nothing per row.
- **Compatibility check.** A one-off run with released `lbug_cli` `v0.21.1` is done
  outside `check` and recorded in this change directory. It verifies that:
  - a native read-write open succeeds while Ladybug4j has the database open;
  - a native commit plus checkpoint makes the next Ladybug4j validation fail with
    `LBJ-storage-database-changed`;
  - the components that changed are reported, on the filesystem where the run happened.

## Design decisions left to this change

- **Racy baseline.** If a checkpoint write falls in the same filesystem timestamp tick
  as the open-time baseline and leaves the header unchanged, the modification time
  cannot show it. The design picks the rule for a baseline that is too close to the
  current time, and its bound. The rule must not make a freshly written, quiescent
  database unopenable, for example one just created with `lbug_cli`. Whatever risk
  remains is stated in the support-matrix scope.
- **Validation cost.** Per published batch this is one `stat` of the path and one
  header-page read. The design measures it on the streaming smoke case and records the
  numbers. If it shows up in measurements, the design may drop the header read from
  per-batch validation, but not from snapshot acquisition.

## Non-goals

- Seeing data committed but not yet checkpointed (WAL replay; change 71's decision).
- Reloading a changed database in place.
- An opt-in mode that holds a shared lock for the `Database` lifetime. It is left out
  until a measured need appears, and could then be its own change.
- Same-process native `liblbug`, and other hosts writing over network filesystems whose
  attribute caching hides changes. Both are documented as unsupported.
- Writes.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `storage/page-access`:
  - adds the checkpoint fingerprint, its open-time capture, the validation points and
    the stale-database state;
  - removes the forward reference to a POSIX lock from "One handle per database file for
    its lifetime". The one-handle rule stays.
- `processor/pipeline-runtime`:
  - "Read-only snapshot execution" adds fingerprint validation at acquisition;
  - a new requirement adds validation before batch and end-of-stream publication;
  - "Stream errors after the first batch" covers the new failure.
- `storage/indexes`, `storage/planner-statistics`: lazily built state is validated
  before it is published.

## Impact

Affects `storage` (fingerprint, page file), `processor` (root result publication),
`main` (database open and stale state), and the index and statistics loaders.

Support-matrix delta: a new storage entry for checkpoint detection with the qualified
guarantee above. The `PendingWalArtifacts` entry is unchanged.
