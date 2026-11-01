# Proposal

Depends on: 88-retarget-native-v0-22-1.

## Why

Ladybug4j refuses to open a database that has a pending WAL, frozen WAL, or shadow
file beside it. With default settings, native `v0.22.1` leaves no such artifact after a
clean close: `forceCheckpointOnClose` and `autoCheckpoint` default to true, with a 16 MiB
`checkpointThreshold` (`src/include/main/database.h`), and `Database::~Database`
checkpoints a read-write database (`src/main/database.cpp`). A pending WAL remains only
when:

- a native process crashed or was killed;
- a native writer still has the database open (concurrent reading of such a database is
  parked in `openspec/README.md`);
- `force_checkpoint_on_close` or `auto_checkpoint` was turned off.

Native read-only open still replays an active WAL in memory without checkpointing, and
refuses only while frozen-WAL or shadow checkpoint recovery is pending
(`src/storage/wal/wal_replayer.cpp`). Matching that needs in-memory WAL replay (MVCC
visibility, local storage overlays, catalog changes) without mutating files. That is a
large investment for an exceptional state, so it needs an explicit, measured decision.

The current refusal text also tells the user to "remove [the artifacts] after confirming
native recovery is not needed". Native `v0.22.1` warns against deleting WAL or shadow
files, because they hold committed changes.

## What Changes

- A decision record in this change's `design.md`:
  - a measured inventory of the WAL record kinds that native `v0.22.1` leaves behind in
    the three cases above, collected with the existing W0 inspector on generated
    databases;
  - the replay semantics each kind would require;
  - an estimate of the replay work.
- Decision, taken by the maintainer: option (a). Ladybug4j keeps requiring a
  checkpointed database. WAL replay stays parked, and the inventory and estimate are
  kept for a later reconsideration.
- The pending-artifact refusal diagnostic is rewritten for people: it names every
  detected artifact, says that Ladybug4j cannot read changes that were not
  checkpointed, and tells the user how to checkpoint the database with Ladybug. It no
  longer suggests deleting artifacts.
- No replay code. The replay, shadow, and checkpoint placeholders stay as they are.

## Non-goals

- Implementing replay or any part of it.
- Changing `wal inspect` reports.
- Detecting a native writer that currently holds the database open.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `storage/wal-read`: the pending-artifact refusal diagnostic, at open and at read-snapshot
  acquisition, gives the people-facing remediation instead of the W0 wording.

## Impact

- `storage`: the refusal message of the pending-artifact guard and its tests.
- Every surface that shows that message verbatim (Java open, client session open, Python
  and CLI open errors) shows the new text; no mapping code changes.
- `support-matrix.json` text for the guard, if it quotes the diagnostic.
