# Proposal

Draft stub from change 072 (2026-12-22); the maintainer places it in the order table.

Depends on: 072-look-up-a-small-build-side-instead-of-hashing (design D1).

## Why

072 attributed LDBC SF1 q04 (a 28-row hash-join build whose semi mask drives a node scan) on AWS c7i host A
(Xeon 8488C, C1E/C6 off, warm, interpreted, 1 worker, async-profiler and JFR, one session). Its measured loop is
39 % of the samples, and three costs that do not depend on the build's size take a large part of it:

- zeroed allocations of the hash table's first chunk per partition (`HashTable$WorkerPartitions.writableChunk`,
  2.4 % of samples) and of the semi-mask bitmap over the whole node domain (`SemiMask.create`, 1.8 %), both sized
  by configuration, not by the 17 to 99 build rows of q04, q06, q25 and q29;
- segment statistics checks (`Column.keepRelevantSegments` and `firstAtOrAfter`, 7.1 % together) that run over
  every visible row of a batch before the sparse semi mask drops almost all of them;
- the hash-join build's own time: 27 µs for 28 rows in q04, 73 µs for 99 rows in q25 (JFR inclusive minus input).

072 bounded a run-time lookup switch at about 7 % of q04 and did not build it. It also cached each column's
page count, the largest profile share (4.8 % of samples), and measured no change on q02, q04, q06, q12, q16, q18,
q25 or q29 at 1 and 8 workers (0.98 to 1.02 with a noise twin of 0.98 to 1.02), so it was reverted. These queries
run in 0.1 to 0.8 ms, and profile shares do not translate into wall time there. This change needs an end-to-end
bound before code.

## What Changes

- Size a build's first hash-table chunk and its semi mask from the rows the build holds when it is small (chunk
  growth must keep the reference encoding, which carries the chunk shift).
- Apply a sparse semi mask before the segment statistics checks of a masked node scan; the in-memory conformance
  scan and the per-filter drop counters change with it.
- Gate: LDBC SF1 regression q02, q04, q06, q12, q16, q18, q25 and q29 at 1 and 8 workers against the tree without
  it, native, a noise cell and four forks.

## Impact

processor (hash table chunk allocation, semi masker), storage (masked node-group scan, filter order and counters),
storage test fixtures (in-memory scan).
