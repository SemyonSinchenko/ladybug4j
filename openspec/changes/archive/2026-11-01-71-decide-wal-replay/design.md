# Design

## Context

See `proposal.md` for why. The state this decision starts from:

- Normal open and every read-snapshot acquisition refuse when `<db>.wal`,
  `<db>.wal.checkpoint`, or `<db>.shadow` exists (`storage/PendingWalArtifacts`). The
  check tests existence only and never opens the artifact.
- W0 inspection (`storage/wal/WalInspector`, CLI `wal inspect`) frames, checksums, and
  classifies every `v0.22.1` record type. `WalReplayer` and `CheckpointApplication` are
  placeholders that fail before touching a file.
- Native `v0.22.1` checkpoints on close and when the WAL passes 16 MiB, unless
  `force_checkpoint_on_close` or `auto_checkpoint` is off. Native read-only open replays
  an active WAL in memory (`WALReplayer::replayActiveWAL`, `replayWALRecord`) and refuses
  while frozen-WAL or shadow checkpoint recovery is pending.
- The current refusal text is
  `database <db> has pending write-ahead artifacts (<class> at <path>, …); normal open
  refuses because W0 read-only inspection does not replay or recover. Inspect the
  artifacts read-only instead, or remove them after confirming native recovery is not
  needed.` It reaches people unchanged through `Database` open, `ClientErrors.mapOpen`
  (Python and CLI), and `Inspector`.

## Goals / Non-Goals

**Goals:**
- Record, with measured numbers, which record kinds a pending WAL holds in the three
  situations that leave one, and what replaying each kind would take.
- Record the maintainer's decision, option (a), and the conditions for reopening it.
- Make the refusal a people-facing message with a safe remediation (spec delta
  `storage/wal-read`).

**Non-Goals:**
- Any replay, overlay, or MVCC code; any change to `WalReplayer`, `WalReplayPlan`, or
  `wal inspect` reports. The `replay`/`shadow` fields of `wal inspect` JSON keep their
  W0 wording: that report is a diagnostic tool, and the spec delta does not touch it.
- New committed fixtures. The inventory supports a decision, not a binding format fact,
  so its generated databases and scripts stay local and uncommitted.

## Decisions

### D1. Option (a): keep requiring a checkpointed database

Ladybug4j keeps refusing pending artifacts. WAL replay stays parked in
`openspec/README.md`, now pointing to this change's inventory and estimate.

Why: with default native settings a pending WAL exists only after a crash, while a
native writer still has the database open, or with checkpointing turned off. The first is
fixed by one native read-write open; the second is the parked concurrent-reader case,
which replay alone would not make safe (the WAL keeps growing under the reader); the
third is a user choice with a one-statement fix (`CHECKPOINT`). Replay, by contrast,
touches every read path (see D3), so it costs far more than the state it serves.

Alternative (b), schedule replay as a sequence of changes: rejected for now. Reopen it
when one of these holds: the maintainer needs Ladybug4j to read databases a native
writer is still using, or the inventory shows a common workload whose WAL survives a
default-settings clean close.

### D2. Inventory method

Measure with the released `v0.22.1` CLI, identity-verified as in
`tools/generate-wal-fixtures.py` (`check_oracle`), and the Java W0 inspector
(`ladybug4j wal inspect --json`). Scripts and generated databases stay local and
uncommitted; only the resulting table goes into this design.

Workloads, each small (at most a few thousand rows) and run on a fresh database:

| ID | Workload |
|---|---|
| W1 | `CREATE NODE TABLE` + `CREATE REL TABLE` + `COPY` from CSV (bulk load) |
| W2 | single-row `CREATE` of nodes and relationships, one transaction each |
| W3 | `MERGE` of existing and new keys |
| W4 | `SET` of node and relationship properties |
| W5 | `DELETE` of nodes and relationships, then `DETACH DELETE` |
| W6 | `ALTER TABLE` (add, drop, rename property), `DROP TABLE`, `CREATE SEQUENCE` + `nextval`, `SERIAL` keys |
| W7 | W1 followed by W2–W5 on the loaded tables (a mixed session) |

Ways to leave a WAL behind:

| ID | Mode |
|---|---|
| L1 | `CALL force_checkpoint_on_close=false; CALL auto_checkpoint=false;`, then a normal exit |
| L2 | default settings, process killed with SIGKILL after the last commit (crash, or a writer still open) |
| L3 | default settings, normal exit (control: expected to leave no WAL) |

Frozen-WAL and shadow artifacts come only from a crash during a checkpoint. They are
not measured: the W0 fixture set already has such files, and option (a) refuses them
like any other artifact.

For each workload × mode, record: whether each artifact exists, WAL size in bytes,
record count per `WalRecordType`, number of committed transactions, and the W0 support
status of each record (`DECODED`, `PARTIAL`, `OPAQUE`). Also record whether a COPY in W1
produces `TABLE_INSERTION_RECORD`s or only `COPY_TABLE_RECORD` (native
`replayCopyTableRecord` is a no-op, so COPY data reaches the file another way, and
replay would have to account for that).

### D3. Replay semantics per record kind (from `wal_replayer.cpp` and `records/`)

| Record kind | What native replay does | What Ladybug4j would need |
|---|---|---|
| `BEGIN_TRANSACTION`, `COMMIT` | open/commit a recovery transaction; drop records after the last commit | transaction boundaries: already classified by W0 |
| `CREATE_CATALOG_ENTRY`, `DROP_CATALOG_ENTRY`, `ALTER_TABLE_ENTRY` | apply catalog changes | a catalog overlay over the decoded catalog, including dropped and renamed tables and columns; full decoding of today's opaque bodies |
| `CREATE_INDEX` | create an index entry | an overlay for index catalog entries; rebuilt indexes must see it |
| `TABLE_INSERTION` (node and rel) | insert value vectors into local storage, then commit | per-table in-memory node groups and relationship-append overlays read by node scans, CSR expansion, and primary-key lookups; full value-vector decoding for every type |
| `NODE_UPDATE`, `REL_UPDATE` | update one column for given offsets | per-column update overlays read by scans and lookups |
| `NODE_DELETION`, `REL_DELETION`, `REL_DETACH_DELETE` | delete rows and their edges | deletion masks for node scans, CSR expansion, counts, and statistics |
| `COPY_TABLE` | nothing | nothing: `v0.22.1` never writes this record (see Inventory results) |
| `UPDATE_SEQUENCE`, `UPDATE_SEQUENCE_NAMED` | advance sequence state | sequence state overlay, used only for `currval`-like reads |
| `LOAD_EXTENSION` | run extension init | refusal: extensions are out of scope |
| `CHECKPOINT` | marks shadow-page application | shadow parsing and application: refusal stays |

Planner statistics, rebuilt indexes, the checkpoint fingerprint, and the page cache all
assume the file is the whole truth. Each would need to account for overlays.

Measured (see Inventory results): the workloads produced 12 of the 17 record kinds.
`COPY_TABLE`, `CREATE_INDEX`, `UPDATE_SEQUENCE`, `LOAD_EXTENSION`, and `CHECKPOINT`
never appeared. `COPY_TABLE` has no writer at the tag. `CREATE_INDEX` was not exercised,
because no workload creates a secondary index. `UPDATE_SEQUENCE` (unnamed) has no
writer at the tag either: `LocalWAL::logUpdateSequenceRecord`
(`src/storage/wal/local_wal.cpp`) writes the named record. `LOAD_EXTENSION` and `CHECKPOINT` are outside these
workloads by construction. Of the kinds that appeared, every record framed and
checksummed cleanly. Three kinds are not fully decoded by W0 today:
`CREATE_CATALOG_ENTRY` and `ALTER_TABLE_ENTRY` are `OPAQUE`; relationship insertions,
`SERIAL` node insertions, `REL_UPDATE`, `REL_DELETION`, and `REL_DETACH_DELETE` are
`PARTIAL`.

### D4. Estimate

Estimate, refined with the measured inventory: five changes of the size of change 43,
in this order:
1. Full decoding of the record kinds that appeared: the `OPAQUE` catalog bodies
   (`CREATE_CATALOG_ENTRY`, `ALTER_TABLE_ENTRY`) and the `PARTIAL` relationship and
   `SERIAL` value vectors. Excludes `CREATE_INDEX`, `LOAD_EXTENSION`, and `CHECKPOINT`.
2. A catalog overlay for created, dropped, altered, and renamed tables and columns, and
   for sequence state (`UPDATE_SEQUENCE_NAMED`). Excludes index catalog entries.
3. Node-group insertion overlays with primary-key visibility (`TABLE_INSERTION` for node
   tables; 104 of 113 transactions in the mixed W7 session are single-row inserts).
4. Node update and deletion overlays for node scans and lookups (`NODE_UPDATE`,
   `NODE_DELETION`).
5. Relationship overlays through CSR expansion, counts, and statistics (relationship
   `TABLE_INSERTION`, `REL_UPDATE`, `REL_DELETION`, `REL_DETACH_DELETE`).

The fingerprint and snapshot rules must change as well, so that a growing WAL is
detected. The estimate excludes the concurrent-writer case, frozen-WAL and shadow
recovery (which stay refused), secondary-index replay, and extensions. COPY needs no
replay step, because COPY data never enters the WAL (see Inventory results).

### D5. The refusal message

The message is written for people (see the spec delta). Target text:

```
Cannot open <db>: it has changes that are not checkpointed yet (<path>[, <path>…]).
Ladybug4j reads only checkpointed databases. Open the database once with Ladybug in
read-write mode and close it, or run CHECKPOINT in Ladybug, then try again.
```

- Paths are listed in the existing detection order: active WAL, frozen WAL, shadow.
- `PendingArtifact.artifactClass` stays as the internal name used by `detect`. It no
  longer appears in the message.
- The message has no capability-level names, and it never suggests deleting a file:
  native `v0.22.1` warns that these files hold committed changes.
- Open and snapshot acquisition keep sharing one builder, so their texts stay identical.

## Inventory results

Measured on 2026-11-01 with the released `lbug_cli-linux-x86_64.tar.gz` at `v0.22.1`
(SHA-256 `554b279fd8dbab84451761beff803590235436d424bfdc54c216e27005195050`, reports
`Lbug 0.22.1`) and `ladybug4j wal inspect --json` built from this tree. Row counts: W1
and W7 copy 2,000 `Person` nodes and 5,000 `Knows` relationships. W2 creates 50 nodes
and 50 relationships, one per transaction. W3–W6 run on a checkpointed base with 100
nodes and 200 relationships. The CLI took statements on stdin; L2 sent SIGKILL after the
last statement had printed its result. No statement failed.

Records lists the kinds other than `BEGIN_TRANSACTION`/`COMMIT`; their number equals
Commits. Support counts the W0 `payloadSupport` of all records, including transaction
boundaries.

| Cell | Artifacts | WAL bytes | Commits | Records | Support |
|---|---|---|---|---|---|
| W1 × L1 | WAL | 731 | 2 | CREATE_CATALOG_ENTRY 2 | DECODED 4, OPAQUE 2 |
| W1 × L2 | none | — | — | — | — |
| W1 × L3 | none | — | — | — | — |
| W2 × L1 | WAL | 21,471 | 102 | CREATE_CATALOG_ENTRY 2, TABLE_INSERTION 100 | DECODED 254, PARTIAL 50, OPAQUE 2 |
| W2 × L2 | WAL | 21,471 | 102 | CREATE_CATALOG_ENTRY 2, TABLE_INSERTION 100 | DECODED 254, PARTIAL 50, OPAQUE 2 |
| W2 × L3 | none | — | — | — | — |
| W3 × L1 | WAL | 1,117 | 4 | NODE_UPDATE 3, TABLE_INSERTION 3, REL_UPDATE 1 | DECODED 12, PARTIAL 3 |
| W3 × L2 | WAL | 1,117 | 4 | NODE_UPDATE 3, TABLE_INSERTION 3, REL_UPDATE 1 | DECODED 12, PARTIAL 3 |
| W3 × L3 | none | — | — | — | — |
| W4 × L1 | WAL | 1,338 | 3 | NODE_UPDATE 11, REL_UPDATE 2 | DECODED 17, PARTIAL 2 |
| W4 × L2 | WAL | 1,338 | 3 | NODE_UPDATE 11, REL_UPDATE 2 | DECODED 17, PARTIAL 2 |
| W4 × L3 | none | — | — | — | — |
| W5 × L1 | WAL | 921 | 4 | TABLE_INSERTION 1, NODE_DELETION 2, REL_DELETION 2, REL_DETACH_DELETE 2 | DECODED 11, PARTIAL 4 |
| W5 × L2 | WAL | 921 | 4 | TABLE_INSERTION 1, NODE_DELETION 2, REL_DELETION 2, REL_DETACH_DELETE 2 | DECODED 11, PARTIAL 4 |
| W5 × L3 | none | — | — | — | — |
| W6 × L1 | WAL | 1,832 | 10 | CREATE_CATALOG_ENTRY 3, DROP_CATALOG_ENTRY 2, ALTER_TABLE_ENTRY 3, UPDATE_SEQUENCE_NAMED 3, TABLE_INSERTION 2 | DECODED 25, PARTIAL 2, OPAQUE 6 |
| W6 × L2 | WAL | 1,832 | 10 | CREATE_CATALOG_ENTRY 3, DROP_CATALOG_ENTRY 2, ALTER_TABLE_ENTRY 3, UPDATE_SEQUENCE_NAMED 3, TABLE_INSERTION 2 | DECODED 25, PARTIAL 2, OPAQUE 6 |
| W6 × L3 | none | — | — | — | — |
| W7 × L1 | WAL | 25,086 | 113 | CREATE_CATALOG_ENTRY 2, TABLE_INSERTION 104, NODE_UPDATE 14, REL_UPDATE 4, NODE_DELETION 2, REL_DELETION 3, REL_DETACH_DELETE 2 | DECODED 294, PARTIAL 61, OPAQUE 2 |
| W7 × L2 | WAL | 24,380 | 111 | TABLE_INSERTION 104, NODE_UPDATE 14, REL_UPDATE 4, NODE_DELETION 2, REL_DELETION 3, REL_DETACH_DELETE 2 | DECODED 290, PARTIAL 61 |
| W7 × L3 | none | — | — | — | — |

No frozen WAL or shadow appeared in any cell. Every inspected WAL has suffix `CLEAN`,
checkpoint class `NONE`, and no file-level diagnostic. No record is `FAILED` or
`UNSUPPORTED`. L1 and L2 produce WALs of the same size and record counts except where COPY ran (W1, W7; see
below). `PARTIAL` records are relationship insertions, `SERIAL` node insertions,
`REL_UPDATE`, `REL_DELETION`, and `REL_DETACH_DELETE` ("fixture-backed typed opaque
value vectors"). `OPAQUE` records are `CREATE_CATALOG_ENTRY` and `ALTER_TABLE_ENTRY`
("outside the W0 semantic scope").

**COPY finding.** COPY writes no WAL record at all, not even its transaction
boundaries: W1 × L1 holds only the two DDL transactions, and W7 × L1 has 113 commits
for 115 statements because the two COPY statements are missing. `CopyTableRecord` is
constructed only in `CopyTableRecord::deserialize`
(`src/storage/wal/records/copy_table_record.cpp`), and `WALReplayer::replayCopyTableRecord`
(`src/storage/wal/records/copy_table_record_replay.cpp`) is empty. Copied rows go
straight to data pages through `NodeBatchInsert::writeAndResetNodeGroup` →
`NodeTable::appendToLastNodeGroup` → `appendToLastNodeGroupAndFlushWhenFull`
(`src/processor/operator/persistent/node_batch_insert.cpp`,
`src/storage/table/node_table.cpp`). They become durable only through a checkpoint, which
`ClientContext` forces for `COPY_FROM` statements when `autoCheckpoint` is on
(`src/main/client_context.cpp`, `setForceCheckpoint`; committed in
`TransactionManager::commit`, `src/transaction/transaction_manager.cpp`). So under
default settings, COPY checkpoints at commit: W1 × L2 leaves no WAL even after SIGKILL,
and W7 × L2 starts its WAL after the COPY, with the DDL already checkpointed. With
`auto_checkpoint=false`, COPY data is lost natively. Reopening a copy of W1 × L1 (data file
and WAL) with the native CLI at default settings returns 0 `Person` and 0 `Knows` rows,
although the session had reported 2,000 and 5,000 copied tuples. Replay therefore never
needs to reconstruct COPY data. A Ladybug4j replay of such a WAL matches native only by
showing the same loss.

**L3 control (D1 reopen condition): no.** No L3 cell (default settings, clean exit)
left a WAL, frozen WAL, or shadow, so the reopen condition is not met and option (a)
stands. The measurement did not cross the 16 MiB auto-checkpoint threshold, and it does
not need to: a clean close checkpoints regardless of WAL size.

## Risks / Trade-offs

- [The inventory finds a common workload that leaves a WAL even after a clean close
  with default settings] → that meets D1's reopen condition. Stop and escalate to the
  maintainer before archiving instead of keeping (a) silently.
- [Native read-only open on a frozen WAL also refuses, but read-write open performs
  recovery] → the remediation names read-write mode explicitly.
- [Tests assert the old substring `does not replay or recover`] → update them to assert
  the new behavior (path names, remediation, no deletion advice). This is a spec change,
  not a weakened test.
- [The release asset is not cached locally and must be downloaded] → reuse the
  identity-verified cache of the fixture generator. If no network is available, report
  it and stop; never substitute another oracle.
