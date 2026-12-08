# spill Specification

## Purpose

Spill files of blocking operator state and the plan-aware memory planner that decides
how much spillable state each consumer may hold: the spill root and its cleanup, the Arrow IPC
file format and its validation, the quota, the spilled-run protocol, and the spill error.

## Requirements

### Requirement: Spilling is off unless a directory is configured
A database SHALL spill only when a spill directory is configured. Without one, no spillable consumer SHALL be registered, no grant SHALL be enforced, nothing SHALL be written outside the database's own files, and a denied reservation SHALL fail with the managed memory error as before. A configured directory SHALL exist and be writable or be creatable; it SHALL be checked, and created when missing, when the database opens, before any database file is read. The spill quota SHALL be a non-negative byte count, where 0 means no quota.

#### Scenario: Default writes nothing
- **WHEN** a database opens without a spill directory and runs a query whose blocking state passes its query limit
- **THEN** the query fails with `LBJ-processor-memory-limit` and no file or directory is created anywhere

#### Scenario: Invalid spill directory
- **WHEN** a database is opened with a spill directory that names an existing regular file, or with a negative quota
- **THEN** open fails with a deterministic argument error before any database file is opened

### Requirement: Spill root layout and ownership
Each open database with a spill directory SHALL create one owner directory under it, named so that it can never match a Ladybug database file or directory, holding a lock that the database holds until it closes. Each execution SHALL write only inside its own subdirectory of that owner directory. Every spill path SHALL be derived from engine-chosen names and SHALL resolve inside the spill directory; no spill path SHALL be derived from query text or user values.

#### Scenario: Two databases share a root
- **WHEN** two databases, in one process or in two, use the same spill directory and both spill
- **THEN** each writes only inside its own owner directory, and neither removes or reads the other's files

#### Scenario: No escape from the root
- **WHEN** a spill path is requested for a name containing `..`, a separator, or an absolute path
- **THEN** the request fails with the spill error before any file is created, and nothing outside the owner directory changes

### Requirement: Spill files are removed on every path
An execution's spill subdirectory and its files SHALL be removed when the execution ends, whether it succeeds, fails, is cancelled, or is closed early, and the owner directory SHALL be removed when the database closes. At open, every owner directory under the spill directory whose lock no live owner holds SHALL be removed, and owner directories with a held lock SHALL be left untouched.

#### Scenario: Cleanup after failure and cancellation
- **WHEN** a query that has written spill files fails, and another is cancelled, while spilling
- **THEN** after each ends, its execution subdirectory no longer exists and the spill bytes reported in the memory status return to their value before the query

#### Scenario: Stale directories after a crash
- **WHEN** a database opens on a spill directory that holds an owner directory without a held lock and another whose lock a live database holds
- **THEN** the unlocked one is removed and the locked one and its files are unchanged

### Requirement: Spill quota and disk space
Spill bytes SHALL be reserved against the quota before they are written, and a spill SHALL check the usable space of the spill directory's file store before it writes a run. A spill that would pass the quota or the usable space SHALL fail the query with the stable spill diagnostic `LBJ-processor-spill-failed`, naming the quota or the disk, its limit, and the requested bytes, and SHALL leave no partial file. Spill bytes SHALL return to the quota when their file is deleted.

#### Scenario: Over quota
- **WHEN** a query under a 4 MiB spill quota must spill more than 4 MiB
- **THEN** it fails with `LBJ-processor-spill-failed` naming the quota, no partial spill file remains, and the quota's used bytes return to zero after the query

### Requirement: Spill files are Arrow IPC streams in the execution layout
A spill file SHALL be an uncompressed Arrow IPC stream: one schema message, record-batch messages, and the end-of-stream marker. Its columns SHALL keep their execution layout, buffer for buffer: no value conversion of export, such as Boolean packing, decimal widening or interval conversion, SHALL be applied, and each field SHALL record its logical type so that reading restores the exact execution form. Fixed-width, string, internal-ID, decimal, 128-bit, interval, temporal, list, array, struct, map and union columns, with nulls, SHALL round-trip. Writing SHALL read the run's own buffers without copying them into an intermediate buffer, and the bytes written and read SHALL be counted under the spill copy reason and in the operator profile.

#### Scenario: Round trip of every type
- **WHEN** runs holding every supported query type, nested forms included, with nulls, empty children, sliced and misaligned buffers, and an empty batch are written and read back
- **THEN** the read runs equal the written runs in values, validity and physical buffer kinds

#### Scenario: Files are readable by Arrow
- **WHEN** a spill file is opened by a standard Arrow IPC stream reader
- **THEN** it reads the schema and every batch without error

### Requirement: Spill files are validated before use
Reading a spill file SHALL treat it as hostile input. Before any declared length, count or offset is used, it SHALL be checked against the run's recorded message offsets and lengths, the file size, the schema and the row count; offsets SHALL be monotonic and within their data buffers; validity tail bits SHALL be zero; and each message body's checksum SHALL equal the checksum recorded when it was written. A failed check SHALL fail the query with `LBJ-processor-spill-failed` naming the file and the check, before the data is used.

#### Scenario: Corrupt and truncated files
- **WHEN** a spill file has one flipped body byte, is truncated inside a message, or has a declared buffer length beyond its body
- **THEN** reading fails with `LBJ-processor-spill-failed` naming the failed check, and no read-back buffer stays leased

### Requirement: Spilled runs return their memory
A run SHALL be spillable only when it is sealed and no reader has pinned it. Spilling a run SHALL write it, then release its memory to the budget at once, not at the end of the execution. Exactly one thread SHALL spill a given run; a run being spilled SHALL NOT be pinned until its spill completes, and a pinned run SHALL NOT be spilled. Reading a spilled run back SHALL lease its memory from the query like the original state.

#### Scenario: Bytes return at spill
- **WHEN** a sealed run of 8 MiB is spilled during an execution
- **THEN** the query's execution bytes fall by the run's bytes before the next batch of its consumer, and the memory status reports the run's bytes as spilled

#### Scenario: Claim races pin
- **WHEN** many threads repeatedly try to spill and to pin the same sealed runs
- **THEN** every run is spilled at most once, no pinned run is spilled, every reader sees the run's exact contents, and every byte is released exactly once

### Requirement: Spill diagnostics
Each spillable consumer SHALL count its spilled bytes, its spilled runs, and the runs spilled by a thread other than its owner. The memory status SHALL report the spill directory, the quota, and the spill bytes on disk, and each running query's spilled bytes. A spill error SHALL be distinguishable from a memory denial.

#### Scenario: Counters after a spill
- **WHEN** a test consumer's run is spilled by its own thread and another by a denied reservation of a different query
- **THEN** the consumer reports two spilled runs, one of them stolen, with their bytes, and the spill bytes on disk return to zero once the runs are dropped
