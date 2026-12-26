# spill Specification

## Purpose

Spill files of blocking operator state and the memory planner that decides how much spillable state each consumer may hold: the spill root and its cleanup, the Arrow IPC file format and its validation, the quota, grants, and the spilled-run protocol.

## Requirements

### Requirement: Spill options
A database SHALL take a spill directory (absent by default) and a non-negative spill quota in bytes (default 0, no quota), and SHALL spill only when a directory is configured; without one, no spillable consumer is registered, no grant is enforced, nothing is written outside the database's own files, and a denied reservation fails with the managed memory error. A configured directory SHALL be checked, and created when missing, at open before any database file is read.

#### Scenario: Default writes nothing
- **WHEN** a database opens without a spill directory and runs a query whose blocking state passes its query limit
- **THEN** the query fails with `LBJ-processor-memory-limit` and no file or directory is created anywhere

#### Scenario: Options reported
- **WHEN** a database opens with a spill directory and a 1 GiB quota
- **THEN** its memory status reports the directory, a quota of 1,073,741,824 bytes and zero spill bytes

#### Scenario: Invalid spill options
- **WHEN** a database is opened with a spill directory that names an existing regular file, or with a negative quota
- **THEN** open fails with a deterministic argument error before any database file is opened

### Requirement: Spill root layout, ownership, and cleanup
Each database with a spill directory SHALL create one owner directory under it, never matching a Ladybug database file name, holding a lock until the database closes; each execution writes only in its own subdirectory, removed when the execution ends on any outcome, and the owner directory is removed at close. Spill paths SHALL derive only from engine-chosen names and resolve inside the directory. At open, unlocked owner directories SHALL be removed and locked ones left untouched.

#### Scenario: Two databases share a root
- **WHEN** two databases, in one process or in two, use the same spill directory and both spill
- **THEN** each writes only inside its own owner directory, and neither removes or reads the other's files

#### Scenario: No escape from the root
- **WHEN** a spill path is requested for a name containing `..`, a separator, or an absolute path
- **THEN** the request fails with the spill error before any file is created, and nothing outside the owner directory changes

#### Scenario: Cleanup after failure and cancellation
- **WHEN** a query that has written spill files fails, and another is cancelled, while spilling
- **THEN** after each ends, its execution subdirectory no longer exists and the spill bytes reported in the memory status return to their value before the query

#### Scenario: Stale directories after a crash
- **WHEN** a database opens on a spill directory that holds an owner directory without a held lock and another whose lock a live database holds
- **THEN** the unlocked one is removed and the locked one and its files are unchanged

### Requirement: Spill quota and disk space
Spill bytes SHALL be reserved against the quota before they are written, and a spill SHALL check the usable space of the spill directory's file store before writing a run. A spill that would pass the quota or the usable space SHALL fail the query with `LBJ-processor-spill-failed`, naming the quota or the disk, its limit, and the requested bytes, and SHALL leave no partial file. Spill bytes SHALL return to the quota when their file is deleted.

#### Scenario: Over quota
- **WHEN** a query under a 4 MiB spill quota must spill more than 4 MiB
- **THEN** it fails with `LBJ-processor-spill-failed` naming the quota, no partial spill file remains, and the quota's used bytes return to zero after the query

### Requirement: Spill files are Arrow IPC streams in the execution layout
A spill file SHALL be an uncompressed Arrow IPC stream (schema, record batches, end-of-stream marker) whose columns keep their execution layout buffer for buffer, without export conversions such as Boolean packing, decimal widening, or interval conversion; each field SHALL record its logical type so reading restores the exact execution form. The engine SHALL write and read the IPC messages with its own FlatBuffers encoder and bounds-checked decoder, without Arrow Java. Writing SHALL read the run's own buffers without an intermediate copy; bytes written and read count under the spill copy reason and in the operator profile.

#### Scenario: Round trip of every type
- **WHEN** runs holding fixed-width, string, internal-ID, decimal, 128-bit, interval, temporal, list, array, struct, map and union columns, with nulls, empty children, sliced and misaligned buffers, and an empty batch are written and read back
- **THEN** the read runs equal the written runs in values, validity and physical buffer kinds, and a standard Arrow IPC stream reader reads the schema and every batch without error

#### Scenario: Both directions against a reference implementation
- **WHEN** a spill file is written by the engine and read by Arrow Java's IPC reader, and a stream of the same schemas is written by Arrow Java's IPC writer and read by the engine
- **THEN** both readers return the written values, validity and buffers, and a truncated or corrupted message fails the engine's validation with the spill-file diagnostic

### Requirement: Spill files are validated before use
Reading a spill file SHALL treat it as hostile input. Before any declared length, count, or offset is used it SHALL be checked against the run's recorded message offsets and lengths, the file size, the schema, and the row count; offsets SHALL be monotonic and within their data buffers; validity tail bits SHALL be zero; each message body's checksum SHALL equal the one recorded at write. A failed check SHALL fail the query with `LBJ-processor-spill-failed` naming the file and the check.

#### Scenario: Corrupt and truncated files
- **WHEN** a spill file has one flipped body byte, is truncated inside a message, or has a declared buffer length beyond its body
- **THEN** reading fails with `LBJ-processor-spill-failed` naming the failed check, before the data is used, and no read-back buffer stays leased

### Requirement: Spilled runs return their memory
A run SHALL be spillable only when it is sealed and no reader has pinned it. Spilling a run SHALL write it, then release its memory to the budget at once, not at the end of the execution. Exactly one thread SHALL spill a given run; a run being spilled SHALL NOT be pinned until its spill completes, and a pinned run SHALL NOT be spilled. Reading a spilled run back SHALL lease its memory from the query like the original state.

#### Scenario: Bytes return at spill
- **WHEN** a sealed run of 8 MiB is spilled during an execution
- **THEN** the query's execution bytes fall by the run's bytes before the next batch of its consumer, and the memory status reports the run's bytes as spilled

#### Scenario: Claim races pin
- **WHEN** many threads repeatedly try to spill and to pin the same sealed runs
- **THEN** every run is spilled at most once, no pinned run is spilled, every reader sees the run's exact contents, and every byte is released exactly once

### Requirement: Spill diagnostics and memory classes
Each spillable consumer SHALL count its spilled bytes, runs, and runs spilled by another thread. With spilling on, each `EXECUTION` byte SHALL be spillable (a consumer's runs), pinned (needed in memory by a reader of this or a later pipeline), or working, as set by the owning operator. The memory status SHALL report the spill directory, quota, bytes on disk, and per running query its spilled bytes and bytes per class. A spill error SHALL be distinct from a memory denial.

#### Scenario: Counters after a spill
- **WHEN** a test consumer's run is spilled by its own thread and another by a denied reservation of a different query
- **THEN** the consumer reports two spilled runs, one of them stolen, with their bytes, and the spill bytes on disk return to zero once the runs are dropped

#### Scenario: Classes add up
- **WHEN** a query with a test consumer, a pinned finalized state and running workers is sampled during execution
- **THEN** the memory status reports its spillable, pinned and working bytes, and their sum equals the query's reserved execution bytes

### Requirement: Fair grants from measured bytes
With spilling on, each live spillable consumer SHALL get a grant from measured bytes only, never a planner estimate: the room left after client results, pinned and working bytes, and one batch's growth per consumer, shared max-min fairly per query with live consumers, then per consumer, capped by the query limit. Grants SHALL be recomputed when a query, pipeline, or consumer starts or ends, on pin or unpin, and when a consumer reaches its grant, never per batch.

#### Scenario: Two queries share the room
- **WHEN** two queries each run a test consumer that wants more than half the room
- **THEN** each consumer's grant is half the room, both complete by spilling, and neither query fails for memory

#### Scenario: A small consumer leaves its share to others
- **WHEN** one query's consumer holds 1 MiB and another query's consumer wants most of the room
- **THEN** the second consumer's grant is the room minus the first consumer's bytes, and it does not spill while that room is free

#### Scenario: First come does not take everything
- **WHEN** a query's consumer has borrowed most of the room and a second query then starts a consumer
- **THEN** the first consumer's grant falls to its fair share, its borrowed bytes are spilled, and the second consumer obtains its fair share without failing

#### Scenario: A consumer ends
- **WHEN** one of two queries' consumers ends while the other is at its grant
- **THEN** the remaining consumer's grant is recomputed and grows by the room the ended consumer released

### Requirement: A consumer at its grant spills itself
A spillable consumer SHALL declare an upper bound of one batch's growth and check before a batch grows its state, at every batch or as an amortized check allows: when its open run plus that growth passes half its fair share, or a seal was requested, it SHALL seal once its open run holds a quarter of that growth, or the planner's minimum run size or its grant if either is smaller, and a seal held back SHALL be checked again at the next batch; when its bytes plus that growth pass its grant, it SHALL ask for more and, if refused, spill its own sealed runs on its own thread until it fits. A consumer SHALL NOT wait for memory or for another operator to spill.

#### Scenario: Consumer stays within its grant
- **WHEN** a test consumer appends ten times its grant under a fixed budget
- **THEN** its bytes never exceed its grant plus one batch's growth, it never enters a memory wait, and it completes with every appended value read back

#### Scenario: Consumers at their grants leave room for their next batch
- **WHEN** two queries' consumers grow concurrently until each holds its whole grant
- **THEN** each next batch still fits the budget, both complete by spilling, and neither waits until the memory wait timeout

#### Scenario: A growth bound near half the share
- **WHEN** a test consumer whose fixed 3 MiB growth bound is above half its fair share appends 8 KiB batches under a 4 MiB budget with a 1 MiB minimum run size
- **THEN** every run it seals holds at least a quarter of the growth bound, it seals at most eight runs, it never enters a memory wait, and every appended value is read back

#### Scenario: A doubling growth bound seals at once
- **WHEN** a sort, join or grouped aggregate whose growth bound doubles with its open run spills under a query memory limit
- **THEN** it seals before the doubled growth would pass the limit and completes with the rows of the unlimited run

#### Scenario: An aggregate under a small share
- **WHEN** `MATCH (a:P) OPTIONAL MATCH (a)-[:K]->(b:P) WHERE b.grp < 500 RETURN a.id, a.name, a.flag, b.id` runs over 200,000 in-memory `P` nodes with 3 workers at a limit of 28, 32, 36 and 40 MiB, three runs each
- **THEN** every run returns the rows of the unlimited run with at most 1,000 aggregate resets and reads back at most ten times the bytes it spilled

### Requirement: Denied reservations free spillable memory themselves
With spilling on, a reservation denied by limit or budget SHALL, before failing or waiting, spill sealed unpinned runs on its own thread until the shortfall is covered (bytes borrowed beyond fair shares, then its query's runs above grants, then any of its runs, largest first), never pushing another query below its fair share, and ask consumers above their grants to seal. While others spill its query's runs it SHALL wait for them under the wait timeout, spilling new runs at each poll, then retry.

#### Scenario: A denial in the middle of a batch finds sealed runs
- **WHEN** a reservation passes the query limit in the middle of a batch while the query's consumers hold sealed runs, including an aggregate worker holding its whole grant
- **THEN** the runs are spilled on the requesting thread, the reservation succeeds, no memory error is raised, and the query completes

#### Scenario: Every worker denied at once
- **WHEN** all workers of a query with test consumers are denied in the same instant, with one scheduler thread per worker and no spare thread, or the runs that would free memory belong to workers whose tasks have ended
- **THEN** the waiting threads spill those runs themselves and every query completes within one memory wait timeout, without a thread becoming free first

#### Scenario: A denial while another worker spills
- **WHEN** an aggregate worker's reservation is denied at the query limit while another worker of the query is writing a run to a spill file
- **THEN** the reservation waits for that spill, retries, and succeeds, and the query completes

#### Scenario: No spillable memory left
- **WHEN** several queries run at a budget smaller than their working memory together, with nothing spillable
- **THEN** each query either completes or fails with the managed memory error within its wait timeout, and none hangs

### Requirement: Pipeline start reserves each consumer's minimum
With spilling on, a pipeline with spillable consumers SHALL start only when each of its consumers can obtain the minimum run size from the query's part of the room, shared with the query's consumers that still have an owner (one without an owner holds only spillable sealed runs and SHALL NOT count). Otherwise the start SHALL wait, under the memory wait timeout and observing cancellation, then fail with the managed memory error naming the minimum, before any worker runs.

#### Scenario: Room too small at start
- **WHEN** a pipeline with 16 test consumers starts while the room is below 16 minimum runs, and no other query releases memory
- **THEN** it fails after the wait timeout with the managed memory error naming the minimum run size, and none of its workers ran

#### Scenario: Finished consumers do not dilute a start
- **WHEN** a query holds four earlier consumers and a pipeline with four new consumers starts in a room that gives each of eight consumers less than the minimum but each of four more than it
- **THEN** the start fails while the earlier consumers have owners, and succeeds at once after they finished

### Requirement: Amortized grant checks
A consumer whose growth bound also covers any batches adding a declared number of rows MAY skip its check while the rows added since a check that found it within its fair share and grant stay within that number; it SHALL check again once they would pass it, its grant or fair share changed, or a seal was requested.

#### Scenario: Small batches check once per covered rows
- **WHEN** a consumer whose growth bound covers 100 rows checks before ten batches of 10 rows and then one more row, and before batches after its grant or share changed, a seal was requested, or a check found it over its grant
- **THEN** it measures its bytes at the first batch and at the 101st row, and at every batch of the other cases

### Requirement: Grant checks read maintained byte sums
A row buffer SHALL keep the bytes of its non-nested buffers and its first buffer group as a running sum, updated where it allocates, grows, restores or releases a buffer, so a consumer's grant check reads them without walking the buffers; only nested value stores, which grow on their own, MAY be walked. The sum SHALL equal a walk over every buffer at every point a consumer reads it. Appended bytes SHALL be recorded in the shared memory metrics from a writer-local count, at least every 1 MiB, when the writer hands the buffer on, and when the buffer closes, so the recorded totals of an execution are unchanged; a result batch's buffer SHALL record each append at once.

#### Scenario: Running sum equals the walk
- **WHEN** randomized batches of 1 to 1,024 rows of string, fixed-width, internal-ID and Boolean columns are appended to row buffers whose first allocation holds 1, 64 or 2,048 rows
- **THEN** after every append the buffer's allocated bytes equal the walk over its buffers, and after close both are zero

#### Scenario: Deferred copies are all recorded
- **WHEN** those appends run and the buffer closes
- **THEN** before close the shared result-copy counter trails the buffer's appended bytes by less than 1 MiB, and after close it has grown by exactly the appended bytes

### Requirement: Hash-table grant checks measure touched partitions
A hash table's worker partitions SHALL keep the grant check's byte terms per partition (open bytes, the next chunk a batch may open, the larger of the next string buffer and the list stores) with their totals, and SHALL measure again only the partitions an append or an aggregate update touched since the last check at a batch boundary, or every partition after a seal, a close or a change of the batch size. The totals SHALL equal a walk over every partition whenever read.

#### Scenario: Cached terms equal the walk
- **WHEN** string-keyed entries are appended and inserted into a worker's partitions in batches, with reads between two batch boundaries, boundary checks and partial seals
- **THEN** after every step the open bytes and the growth bound equal a walk over every partition, for the worker's batch size and for batches of one entry

#### Scenario: A boundary check of touched partitions allocates nothing
- **WHEN** a warmed worker's partitions are marked touched and checked at a batch boundary many times
- **THEN** each check allocates no heap bytes

### Requirement: Accumulate grant checks count the rows they append
An accumulate worker SHALL pass to its grant check the most rows the next block adds to any one buffer of its table (the block's tuple rows, and the list rows a seal makes it append again). Its consumer SHALL cover one block of rows per measurement when every column of the table has a fixed width, a Boolean or an internal ID, and SHALL measure at every block when a string or nested column's bytes may grow beyond its rows.

#### Scenario: Covered rows follow the column forms
- **WHEN** accumulate consumers with a first allocation of 2,048 rows are opened over a flat payload and a list group of internal IDs and 64-bit integers, and over the same shapes with a string column in the list group or in the flat payloads
- **THEN** the first covers 2,048 rows per measurement and the others measure at every block
