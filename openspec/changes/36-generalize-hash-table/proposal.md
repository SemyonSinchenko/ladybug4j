# Proposal

Depends on: 35-2-slim-dependencies-and-fat-jar.

## Why

The only hash table today is the join build table. It has three limits:

- **Keys and join types.** It handles INNER joins on node-ID keys only
  (`processor/PhysicalMapper.java:155-167`).
- **Row count.** Row IDs are capped at about 2^31 rows (`processor/JoinHashTable.java:50`).
- **Spill shape.** Worker partitions are concatenated rather than partitioned by hash,
  and its control regions are raw segments, not Arrow-compatible buffers.

Hash aggregate (43), DISTINCT (44), the spill changes (48–51), OPTIONAL MATCH (68) and
EXISTS/COUNT (70) all need a value-keyed hash table that can spill.

Building one table for joins and a second for aggregation would duplicate the hard
parts: hashing, collision handling, partitioning, memory accounting and spill. The ID
hash is already defined twice (`JoinHashTable.java:124` and
`function/hash/VectorHashFunctions`; change 25 report REF-02). If those two copies
drift apart, join matches are silently dropped.

## What Changes

- **One hash-table core** in `processor`, with off-heap struct-of-arrays storage leased
  from the `EXECUTION` pool:
  - keys are one or more columns of any type that can reach execution: fixed-width,
    internal-ID or byte-string;
  - payload columns, plus per-entry state slots for later aggregate use;
  - row references are not limited to 2^31 rows.
- **Partitioned by hash bits from the start.** Each worker builds its own partitions,
  and they are merged per partition. One partition can be released or written
  separately, so changes 48–51 can spill whole partitions without a redesign.
  - Key and payload columns use the Arrow-compatible physical layout, so a spilled
    partition is written as Arrow IPC without conversion.
- **One hash function** for keys, matching the native murmur and combine rules,
  defined once and used by the join, the vector hash kernels and the table (resolves
  REF-02).
- **Hash join moves onto the core.**
  - Fast paths are kept and chosen per build from exact build facts, never per row:
    - the direct directory for dense node IDs;
    - the chained directory for everything else.
  - Semi-mask (SIP) semantics are unchanged.
  - The join types stay INNER. The probe interface must not prevent left, mark and
    count probes (changes 68 and 70).
- **Evidence.**
  - Allocation-budget tests for build and probe.
  - A focused JMH smoke run with the change-27 harness comparing the node-ID join
    before and after the move. A regression is investigated and recorded in this
    change directory; it is not waived silently.
- **Tests (unit first):**
  - multi-column, string and null keys;
  - duplicates and collisions under a forced hash;
  - empty and skewed partitions;
  - multiple workers;
  - memory-limit errors;
  - every existing join test unchanged.

## Non-goals

- Aggregate and DISTINCT operators (changes 43–44).
- The spill protocol and spill files (changes 48–51).
- Left, mark and count join semantics (changes 68 and 70).

## Capabilities

### New Capabilities
- `processor/hash-table`: key encoding, layout, partitioning, memory accounting and
  the hash function.

### Modified Capabilities
- `processor/id-hash-join`: built on the shared core. The row limit and the key
  restriction are removed from the table, and the supported join surface is
  unchanged.

## Impact

`processor` and `function` (hash kernels). Support-matrix delta: the hash-join entry's
scope text changes. No new query capability.
