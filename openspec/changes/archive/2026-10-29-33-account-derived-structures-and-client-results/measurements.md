# Measurements: off-heap rebuilt indexes (smoke)

**This is a smoke result, not a full benchmark.** It is one local run of the `smoke` preset per
tree. The full AWS matrix was not run.

## Scope

- Command: `./gradlew jmh -Ppreset=smoke -Pinclude='StorageReadBenchmark.rebuiltPrimaryLookup'`.
- Preset `smoke`: 1 fork, 2 × 1 s warm-up, 3 × 1 s measurement, `-prof gc`.
- Fixture: `fixtures/native-v47/indexes/index-db` (2,367,488 bytes), opened with the native index
  gates closed (`IndexCapabilities.CLOSED`), so both `_PK` indexes are rebuilt.
- `rebuiltPrimaryLookupInt64`: one `_PK` lookup per operation on the 400-row `Person` table
  (INT64 key), cycling over keys 1..400, through one read context.
- `rebuiltPrimaryLookupString`: one `_PK` lookup per operation on the 4-row `StringPk` table
  (STRING key), cycling over its four keys, through the same read context.
- Both indexes are warmed in the trial setup, so every measured lookup hits a built index.
- Same dev container for both runs, one after the other; no other build was running.

## Before (heap arrays, working tree before any code change of this change)

| Benchmark | ns/op | B/op |
|---|---:|---:|
| rebuiltPrimaryLookupInt64 | 61.4 ± 10.8 | ≈ 10⁻³ |
| rebuiltPrimaryLookupString | 78.3 ± 7.9 | 0.001 |

## After (off-heap segments, residency pins, store-level eviction)

Same command, preset, fixture, and container as "before". The benchmark read context now takes
the benchmark governor (`newIndexReadContext(governor)`), and all measured lookups run in one read
window, so after the first pin a lookup re-pins with reference comparisons only.

| Benchmark | before ns/op | after ns/op | before B/op | after B/op |
|---|---:|---:|---:|---:|
| rebuiltPrimaryLookupInt64 | 61.4 ± 10.8 | 69.1 ± 3.3 | ≈ 10⁻³ | 0.001 |
| rebuiltPrimaryLookupString | 78.3 ± 7.9 | 87.6 ± 8.2 | 0.001 | 0.001 |

## Reading

- **Allocation:** zero per lookup. The 0.001 B/op that JMH's GC profiler shows is the same
  per-iteration background noise as before, not a per-lookup object. The exact-zero claim rests on
  `RebuiltIndexAllocationTest`, which measures per-thread allocated bytes with `ThreadMXBean`
  and asserts 0 B per lookup. It covers warm INT64, DATE, and STRING primary lookups, STRING
  ordered equality and range lookups, and a lookup that opens a new window every time.
  Getting there needed one fix: the STRING paths had allocated one `utf8Bytes` slice per hash,
  per key comparison, and per encode. They now read the probe key in place through
  `dataSnapshot()`, `utf8Offset`, and `utf8Length`.
- **Time:** about 12% slower per lookup on both cases (+7.7 ns INT64, +9.3 ns STRING). Both pairs
  of 99.9% intervals overlap, so three smoke iterations do not establish the difference; the
  direction is consistent across both cases. The likely costs are bounds-checked
  segment reads in place of heap array reads, and the per-lookup pin check, a short
  reference-comparison loop over the window's pinned indexes. This is the regression the
  design's risk section anticipated, and it is reported here for the maintainer to weigh
  against the object-graph rule. It was not profiled further.
- This is a smoke run on a 400-row and a 4-row table. It says nothing about large indexes, cache
  misses, or concurrent readers.
