# Design

## D1. Census at the start

Task 1.1 added a database-wide arena census to `MemoryManager` (`ArenaCensus`, exposed as
`MemoryStatus.arenas()`: one `ArenaCount(pool, holderKind, reason, purpose, opened, closed)` per
key, `ArenaReason` per open) and the runner fact `memory.arenaCensusPerExecution` (census delta per
measured execution, every lifetime). The older `arenaClosesPerExecution` counts only the execution
governor. Recording is one adder increment per arena open or close.

Tree before this change, LDBC SF0.1, 30-query regression set, interpreted, Java `QueryResult`
drain with a reused prepared statement, laptop. Counts are deterministic and identical at 1 and 4
workers; morsels per execution (1-28) do not change them. Shared-arena closes per execution:

| query | rows | execution region | region growth | client result | total |
|---|---|---|---|---|---|
| q01-q07, q09, q10 | 0 | 1 | 0 | 0 | 1 |
| q08, q12-q16, q18, q20 | 1 | 1 | 0 | 2 | 3 |
| q11 | 1 | 1 | 1 | 1 | 3 |
| q17, q19 | 1 | 1 | 0 | 1 | 2 |
| q21-q29 | 1 | 1 | 0 | 3 | 4 |
| q30 | 1 | 1 | 20 | 3 | 24 |

- The execution region already closed 1 arena per execution. Its only exclusions were growth
  (`REGION_GROWTH`, purpose `SCRATCH`): q11 1 and q30 20 (COUNT DISTINCT state growing past half a
  chunk; about log2 of the state size, so it grows with scale). So 28 of 30 queries had exactly 1
  execution close. `SIZE`, `CAP`, `LIMIT`, `ADOPTED` and `CHECKED_LEASE` were 0 everywhere.
- Client results (`CLIENT_RESULTS/result`, owner mode) were the dominant remainder: one arena per
  first buffer group plus one per variable-width column's byte buffer per batch (1 for a count, 2
  for one string column, 3 for two), plus one per geometric growth step of each column while a batch
  fills. Closed on the thread that releases the last authority, for exports the consumer's release
  thread.
- Statement-retained chunks (`DERIVED/retained chunks`), derived structures, the page cache
  (one long-lived scratch arena) and constant folding: 0 closes per steady-state execution. The Arrow
  export layer itself added 0 for these queries (no `BOOL` columns).
- q01-q10 return 0 rows at SF0.1 (their keys exist only at SF1), so the client-result part of q03
  and q09 shows only at SF1. A q03 with an existing key closed 2 (region and one result arena).

Export path (ClientSession prepare, run and Arrow C stream drain, importer releasing every array,
fresh prepare per execution), closes per execution:

| query | workers | batches | rows | result owner | result grown | total |
|---|---|---|---|---|---|---|
| q19 | 1, 4 | 1 | 1 | 1 | 0 | 2 |
| q20 | 1, 4 | 1 | 1 | 2 | 0 | 3 |
| 1 000 rows, 2 columns | 1, 4 | 1 | 1 000 | 1 | 1 | 3 |
| 100 000 rows, ID and string | 1 | 7 | 100 000 | 31 | 16 | 48 |
| 100 000 rows, ID and string | 4 | 8.15 | 100 000 | 24.75 | 64 | 89.75 |
| 100 000 rows, one INT64 | 1 | 7 | 100 000 | 14 | 6 | 21 |
| 100 000 rows, one INT64 | 4 | 8.05 | 100 000 | 16.1 | 23.9 | 41 |

(Each total includes the execution region's 1 close.) Client-result closes grew linearly with
batches and logarithmically with rows per batch, and more workers produced more, smaller batches.
The SF1 census was not run before the implementation; the gate (D8) records it.

## D2. Region set, decided from the data

- **Result-stream region (new).** `SegmentLifetimeMode.RESULT_STREAM_REGION` and
  `ResultStreamRegion`: a client result's buffers (root-collector batches, their growth, buffers the
  Arrow export allocates) are zeroed slices at 64-byte offsets of 64 KiB chunks that share one shared
  arena per epoch. Members keep a `MemoryOwner` as logical authority and are publishable: a
  publication retain is an Arrow reference on the member's chunk, sliced to the member
  (`ArrowSegments.retainSlice`), so `PublicationRetain`, `exportView` and nested publication work
  unchanged and Arrow reference counts stay authoritative. A member's last close marks its slice
  closed. Both result governors use it: `Connection.openResults` and `ArrowExport.openHolder`
  (session-table exports). The support entry is `LBJ-common-result-stream-region`, ownership
  `EXECUTION_GLOBAL`; no new ownership class, so architecture/ladybug-contracts "State ownership
  classification" is unchanged.
- **Execution-region growth (changed rule).** A grown replacement stays a member at any size while
  closed-but-unreleased bytes plus the replacement stay within the cap; past it the replacement takes
  an owner arena counted `CAP`. First allocations keep the 1 MiB size threshold.
  `RegionFallback.GROWTH`, `ArenaReason.REGION_GROWTH` and the growth threshold are removed (no
  producer left). Geometric growth pins at most its final size again (the replaced sizes sum to less
  than the final size), so the existing cap bounds the cost. Result: q30 21 -> 1, q11 2 -> 1
  execution closes per execution at SF0.1 (D6 for the memory cost).
- **Measured non-goals (not rules).** A prepared-statement region (0 steady-state closes for
  statement-retained chunks at SF0.1, 1 and 4 workers) and database-pool regions (page cache,
  rebuilt indexes, statistics, derived: 0 steady-state closes; their buffers are large, long-lived
  and close only on eviction or database close) would remove no counted close. They keep one owner
  arena per buffer, memory-manager "Statement-retained chunks hold the DERIVED pool" is unchanged,
  and the proposal's "zero balance per region at its close" for statements is not adopted.
- **Confined arenas: rejected.** No counted close belongs to a buffer that one thread allocates,
  reads and frees: the execution region is written by all workers and read by the consumer; result
  batches are written by a worker, read by the consumer and released from any thread (Arrow release
  callbacks, Python GC); growing aggregate state is merged across workers. Worker-local one-thread
  scratch is already a region member with 0 closes. Confined arenas would remove 0 closes and add a
  thread-identity rule to every lease.
- **Epoch arenas: adopted inside the result-stream region**, as its retention mechanism (D3), not as
  a separate lifetime. For the execution lifetime they add nothing: every member dies at execution
  end.
- **One scope for execution and result together: rejected.** It would save 1 close per lookup but pin
  the execution's chunks (q30: 11-13 MB) until the client's last release and mix `EXECUTION` and
  `CLIENT_RESULTS` accounting. Two closes per lookup, one per lifetime, is plan-shaped and
  independent of scale.

Measured after the change (`ClientResultArenaClosesTest`, mid-scale fixture): a one-row lookup and a
100 000-row export with a string column, through the Arrow C stream and the Java result, 1 and 4
workers, close exactly 1 `CLIENT_RESULTS` arena per execution and 0 owner arenas (before: 1-3 and
48-90). LDBC SF0.1 subset (q03 q09 q11 q12 q19 q20 q30): 1 result close for every query that returns
rows, 0 for q03 and q09.

## D3. Retention cap and counted fallbacks

- Retention cap = `min(64 MiB, limit / 4)`, at least one 64 KiB chunk
  (`ResultStreamRegion.Settings.defaults`). When the current epoch's closed-but-unreleased bytes
  reach it, the next allocation retires the epoch and opens a new one (census reason
  `RESULT_RETENTION_CAP`; the first epoch is `RESULT_STREAM_REGION`). A retired epoch closes on the
  thread that releases its last member; an empty retired epoch closes at once; the current epoch
  closes in `MemoryGovernor.close()`, called by the `ResultHolder`'s last token. A client that drops
  its batches closes about one arena per cap of result bytes, never one per batch or buffer.
- Unlike the execution region's `max(64 MiB, limit / 4)`, the retention cap is at most 64 MiB, so
  under a large limit one open epoch pins at most 64 MiB of released batches for as long as the
  client keeps the result; the one-chunk floor keeps small limits valid.
- Fallbacks to an owner arena, counted by reason: a request at or above the cap (`SIZE`), a new chunk
  that does not fit the result's limit (`LIMIT`, opens no epoch). A request between one chunk and the
  cap gets a chunk of its own in the epoch.
- Concurrency: chunks are drawn from the governor (which may wait for budget) outside the region
  monitor; bookkeeping is under the monitor; epoch close (arena close, chunk free, byte return) runs
  outside it. A release never waits behind a budget wait, takes no lock held across execution or
  I/O, and never calls into Python. If an arena close fails, the chunks are deliberately leaked so a
  saved segment can never read freed memory.
- Accounting moves to chunk granularity: a result holder reserves chunk bytes, at most twice its
  member bytes plus one chunk per open epoch. memory-manager, client-session and arrow-export
  scenarios now say "chunk bytes, at least the batches' bytes".

## D4. Pipeline-runtime scenarios

The proposal requires delayed return: a released batch's slice is only marked closed, and the
bytes return when its epoch closes. The pipeline-runtime scenarios "Slow consumer bounds memory",
"Failure discards untaken batches" and "Consumer pause past the deadline", the "Close after one
batch" scenario, and the "Cleanup on every path" and "Closing a stream early" texts asserted
byte-exact release of discarded batches at once. In the stream region that is false by design, so
they are rewritten as bounds: open result batches within the batch window (hand-off capacity, per
worker a full and a filling batch, the taken batch); member bytes within that plus, per open epoch,
the retention cap and one batch (an epoch retires only at the next allocation after its closed
bytes reach the cap, and an epoch a live batch keeps open cannot close); holder bytes within twice
the member bytes plus one chunk per open epoch; and full return once the stream and its last batch
close. `ResultStreamTest` asserts exactly these bounds with a 256 KiB cap (slow consumer: held
1.38 MB, members 1.16 MB, 1 epoch; failure: held 2.75 MB, members 2.20 MB, 2 epochs). Every test
result holder now uses the production stream mode.

## D5. Known risk: one cap per kept batch

The cap applies once per open epoch. A client that keeps one batch from each epoch and releases the
rest keeps every such epoch open, so it pins up to one cap of released bytes per kept batch. The
total stays bounded by the `CLIENT_RESULTS` reservation, which counts every pinned byte under the
result's holder and is limited by the per-query limit; past it, a new chunk falls back to an owner
arena (`LIMIT`) or is denied like any reservation. Clients that drop every batch (one open epoch)
or keep every batch (no released bytes to pin) see no amplification. Not mitigated in this change;
a mitigation would need per-epoch compaction or per-batch arenas, which is what this change removes.

## D6. Execution high-water cost of growth in the region

LDBC SF0.1, laptop, `--memory-budget 8g`, 20 runs, interpreted, without (A) and with (B) the
growth rule:

| query | workers | execution closes A -> B | closed-but-unreleased high-water A -> B | `EXECUTION` high-water A -> B |
|---|---|---|---|---|
| q30 | 1 | 21 -> 1 | 11.1 -> 27.4 MB | 19.9 -> 28.6 MB (+43 %) |
| q30 | 4 | 21 -> 1 | 12.9 -> 29.1 MB | 22.3 -> 30.7 MB (+38 %) |
| q11 | 1, 4 | 2 -> 1 | 1.61 -> 1.75 MB | unchanged (2.1 / 4.2 MB) |
| others | 1, 4 | 1 -> 1 | unchanged | unchanged |

Pinned bytes stay below the 64 MiB minimum cap and far below the budget. At SF1 q30's state is
about 10x larger: if its closed bytes reach the cap, growth falls back counted as `CAP`, bounded by
the allocations past the cap (vector-memory "Shared-arena closes per execution bounded by plan and
morsels"). The gate checks q30's SF1 `EXECUTION` high-water against the budget.

## D7. Tests

- New: `ResultStreamRegionTest` (10: zeroed bounded slices, publication of a range, one arena for
  many batches, saved segments, retention-cap epochs, empty retired epoch, size and limit fallbacks,
  no transfer to another result, leak at close, foreign-thread releases racing allocation),
  `ResultStreamRegionLifetimeTest` (4 close orders and the kept-batch cap), `ClientResultArenaClosesTest`
  (1 result close per execution independent of rows, 1 and 4 workers, Arrow C stream and Java
  drain), `ArenaCensusTest`, and `PointLookupArenaClosesTest` census attribution (the existing
  two-scale lookup test keeps "exactly one execution arena" at both scales).
- Changed: `ExecutionRegionTest` (growth in the region, growth past the cap), mode-parameterized
  suites now also run the stream mode (`ExecutionEnd`), `ResultStreamTest` bounds (D4),
  `DatabaseMemoryTest` and the Arrow export tests at chunk granularity ("no open slice, bytes 0 after
  the holder's last token").
- Arrow bridge stress tests unchanged and green: `ClientExportTest`, `ArrowBridgeStressTest`
  (byte-identical to the tree before), `python/tests/test_bridge_stress.py` (identical): release
  order, foreign threads, GC-driven release, exit with live arrays, cancellation.
- Run in the container (JDK 25): `:common:test`, `:processor:test`, `:benchmark:test`, `:main:test`,
  the three `allocationTest` tasks, `pythonTest` (783 passed, 1 skipped), `checkFormat`,
  `git diff --check`. The full `check` is part of task 4.2.
- Gap: arrow-export "Backpressure through get_next" has no dedicated test; its bound now refers to
  the pipeline-runtime scenario, which `ResultStreamTest` covers on the same hand-off.
- The benchmark JSON `fallbacksPerExecution` loses its `growth` key; the gate reads
  `memory.arenaCensusPerExecution`, `region.closedUnreleasedHighWaterBytes` and
  `poolHighWaterBytes.EXECUTION` / `.CLIENT_RESULTS`.

## D8. Gate

AWS c7i.4xlarge, 2026-11-21. Each host ran the tree before this change and the change on one host,
in the order before, change, change, before, interpreted, LDBC 30-query set, one fork per run (10-30 s
warm-up, 3-20 s measured window), checksums equal in every cell:

| Cells | Change / before (geometric mean) |
|---|---|
| SF0.1, 1 worker | 0.983 |
| SF0.1, 4 workers | 0.829 |
| SF1, 1 worker | 0.903 (q09 341 to 235 us, q03 about 116-293 to 82 us) |
| SF1, 4 workers | 0.946 |

Two cells regressed in that run. q29 at SF0.1, 1 worker (1-row result) was +15 % (109-114 to 127-134
us): every result stream reserved a whole 64 KiB first chunk; the first chunk is now 4 KiB and grows
by doubling to 64 KiB in the same arena (local first-batch-to-drained 35-41 to 30-33 us). q09 at SF1, 4
workers, was 2.3x (550 to 1,250 us). A three-tree isolation on one host (before, the change, and the
change with client results switched back to per-owner arenas) put it on the result-stream region
(603 / 1,278 / 588 us), with 7 context switches per execution instead of 21.

Those runs left the hosts' deep idle states enabled. The measurement kit's sessions disable C1E and C6
(`session.idle.disabledStates`), and a guest C6 exit costs about 190 us on these hosts. Rerun with C1E
and C6 disabled, SF1, 4 workers, two forks per run, same order:

| Query | Before | Change | Per-owner results | Change / before |
|---|---|---|---|---|
| q03 | 91 us | 92 us | 92 us | 1.011 |
| q09 | 280 us | 205 us | 281 us | 0.732 |
| q29 | 246 us | 224 us | 245 us | 0.911 |
| q11, q19, q20 | | | | 0.985-1.003 |

So the region removes per-owner arena closes on the workers (q09: 21 to 7 context switches per
execution), and on a host that lets idle CPUs reach C6 the fewer wakeups cost exit latency instead:
with deep idle states enabled the same change made q09 2.3x slower. This is a property of the host's
idle policy, recorded here for deployment; under the kit's measurement rules the change wins.
Native in the same session (SF0.1 and SF1, 1 worker) is in the gate data for the ratio tables of the
next checkpoint. Memory high-water stays within the budgets; q30's execution high-water at SF0.1 rose
38-43 % (D6).

The local `check` passes except `checkDatasetManifest` (the LSQB pins, as at HEAD).
