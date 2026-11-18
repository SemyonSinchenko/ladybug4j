# Proposal

Depends on: 135-run-fourth-performance-checkpoint (finding "shared-arena closes per execution grow
with the data"); 127 (one-row primary-key lookup); 131-1 (fixed execution costs).

## Why

A primary-key lookup should cost the same at every scale. LDBC q03 (`MATCH (post:Post {ID: ...})
-[:postHasCreator]->(person)-[:studyAt]->(org)`) takes native 14 us at SF0.1 and 19 us at SF1, while
Ladybug4j takes 55 us and 384 us and stays 16-20x native after a 60-90 s warm-up, so it is not a JIT
effect. q09, q21 and q29 grow the same way. Change 135's steady-state profiles (100 us sampling)
put most of the growth in closing shared memory arenas: per execution, arena close on the query
threads 6 -> 105 us and the VM thread 12 -> 182 us (`VM_HandshakeAllThreads`,
`CloseScopedMemoryClosure`, context switches) from SF0.1 to SF1, while the lookup itself grows
16 -> 43 us. Every `Arena.ofShared()` close is a handshake with every JVM thread; the closes are
reached from the export release (`ArrowArrayStream.release` -> `PublicationRetain.close` ->
`MemoryOwner.closeOwnerArena`). The number of such closes per execution evidently grows with the
data the query touches, which no one-row query should do.

## What Changes

- **Count and attribute:** count shared-arena creations and closes per execution, by owner kind
  (`MemoryOwner` owner arena, lease arena, `ExecutionRegion`), for q03, q09, q21 and q29 at SF0.1
  and SF1, and explain which data-dependent quantity drives the count (pages, segments, column
  chunks, node groups) (design D1).
- **Fix:** bound the number of shared-arena closes per execution by the plan and the morsels
  claimed, independent of the pages, segments and rows read, by the means D1 points to (for
  example one arena per execution for the members that today get their own, or no shared arena
  for single-thread-confined members), within the memory and ownership contract (design D2).
- **Invariant:** a test that a one-row lookup closes the same number of shared arenas at two
  data sizes (spec delta).

## Non-goals

- Cold start (maintainer, 2026-11-17). The general per-execution fixed cost is change 135.5.

## Capabilities

### Modified Capabilities

- `common/vector-memory`: shared-arena closes per execution bounded by plan and morsels.

## Impact

- `common/memory` (`MemoryOwner`, `ExecutionRegion`, `PublicationRetain`), the export release path
  in `main/client`, storage readers that create owners per page or segment.
