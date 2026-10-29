# Proposal

Depends on: 37-stream-results-via-arrow-stream.

## Why

A native read-write process can open, write and checkpoint a database while Ladybug4j
is reading it. Ladybug4j would then decode pages that are being rewritten.

Pinned `v0.21.1` coordinates processes with POSIX `fcntl` record locks:

- **Read-write process.** It opens the main database file with an exclusive
  whole-file `F_WRLCK` held for its lifetime (`storage_manager.cpp`
  `initDataFileHandle` sets `O_LOCKED_PERSISTENT_FILE` when not read-only;
  `local_file_system.cpp` `openFile`). A second process fails with "Could not set
  lock on file".
- **Read-only process.** It takes no lock on the main file. While it replays the WAL
  at open, it takes shared locks on `<db>.checkpoint.intent.lock` and
  `<db>.checkpoint.apply.lock` if those files exist. It refuses with the "checkpoint
  recovery is pending" diagnostic when they are contended, or when a frozen WAL or
  shadow file exists (`wal_replayer.cpp`, `tryAcquireReadOnlyCheckpointLock`).
- **Checkpointer.** It creates both sidecars and takes exclusive locks on them,
  retrying under contention (`checkpointer.cpp` `acquireCheckpointLocks`).

Ladybug4j checks for WAL, frozen-WAL and shadow files at open and once per read
snapshot (`storage/PendingWalArtifacts.java`, `storage/PageFile.java:113`). It takes no
lock and ignores the checkpoint sidecars. So:

- it does not notice a native writer that holds the database open without a WAL yet;
- nothing stops a writer from opening and checkpointing in the middle of a query.

## What Changes

- **Main-file lock.**
  - At open, before any byte of the database or its sidecars is read, Ladybug4j opens
    the main file once and takes a shared, non-blocking lock covering the native lock
    range.
  - If a native writer holds it, open refuses before any side effect, with a
    diagnostic that names the contention, including the holder PID when the platform
    reports it.
  - The lock is held until the `Database` closes. While it is held, a native
    read-write open fails as it does against another native process; native read-only
    opens are unaffected.
- **Checkpoint sidecars.** If either sidecar exists, Ladybug4j takes a shared lock on
  it for the duration of the open-time artifact check, as native read-only open does.
  - Contention refuses with the native read-only "checkpoint in progress" meaning.
  - Sidecars are never created, written or deleted; the read-only invariant stands.
- **Order of checks.** Main-file lock, then sidecar locks, then the WAL, frozen-WAL and
  shadow checks, then the header. This closes the time-of-check gap between the
  checks.
- **One holder per process.**
  - POSIX record locks belong to the process, and closing any descriptor on the file
    drops all of them. The JDK also rejects overlapping locks within one JVM.
  - So every Ladybug4j open of the same main file in one JVM shares one channel and
    one lock, reference-counted and released when the last user closes. Inspectors use
    the same holder.
  - The interrupt-safe I/O from change 35.1 is a prerequisite, because a channel
    closed by an interrupt would silently drop the lock.
- **Filesystems without POSIX locks.** Open refuses with a distinct diagnostic, like
  native "Could not lock file". Whether an explicit opt-out exists is a design decision
  for this change.
- **Tests (no native binary in `check`):**
  - a second JVM process holding an exclusive lock makes open refuse;
  - an open Ladybug4j database makes another process's exclusive lock attempt fail;
  - sidecar contention;
  - the order of checks;
  - two `Database` objects on one file in one JVM;
  - lock release on close and after open failures;
  - interrupts during reads keep the lock.
- **Compatibility.** A one-off check with released `lbug_cli` `v0.21.1`, in both
  directions, is run outside `check` and recorded in this change directory.

## Non-goals

- Reading a database while a native process writes it. Both WAL replay (change 71's
  decision) and that case stay parked.
- Same-process native `liblbug`, which POSIX record locks cannot exclude; it is
  documented as unsupported.
- Non-cooperating mutation (files copied over, other hosts on network filesystems).
- Writes.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `storage/page-access`: lock acquisition, lock lifetime, the per-process holder, and
  the order of open-time checks.
- `storage/wal-read`: the checkpoint sidecar locks join the pending-artifact check.

## Impact

`storage` and `main` (database open and close). Support-matrix delta: a new
storage-access entry for native lock coordination.
