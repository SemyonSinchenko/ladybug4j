# Proposal

Depends on: 135-run-fourth-performance-checkpoint (bimodal forks, OSR test); 132-2-name-per-fork-slow-modes
(per-fork medians, the C1 failure fix); 135-5-1-measure-jit-compile-tail (the measurement its gate uses).

## Why

Some JVMs settle into a slow steady state for the same query. Change 135 ran eight forks per query
and found q11 at 3.5-7.6 ms, q19 at 2.5-12.7 ms, q12 (adaptive) at 1.4-4.5 ms and q17 at
2.1-5.5 ms, with no recompilation storm. In a slow q19 fork C2 compiled
`HashTable$WorkerPartitions.appendEntries` three times as on-stack-replacement (OSR) methods of
70-94 KB of code (about 1 s of compiler time each) and `Column.resolveDenseRanges` at 62-88 KB, and
the hot operator methods (`OrderBySink$LocalState.consume`, `HashAggregate$LocalState.execute`,
`RunSort.insertionSort`, `ChunkedNodeGroup.decodeFiltered`) never received a C2 version of their
own; in the fast fork `appendEntries` compiled to 11-13 KB and the operators reached C2 within
12 s. Turning OSR off (`-XX:-UseOnStackReplacement`) halved the slow forks (q11 4/8 -> 2/8, q19
6/8 -> 3/8) and lowered the pooled medians by 35-36 %. A second cause remains. The maintainer chose
to fix this in the code rather than by JVM flags (2026-11-17).

## What Changes

- **Attribute the remaining cause:** compare fast and slow forks' compilation logs (inlining
  trees, OSR entries, tier transitions of the hot methods) for q11, q12, q17 and q19 with OSR off
  (design D1).
- **Result of the attribution (design D1, decided 2026-11-18):** the remaining cause is the C2
  compile tail sharing the 1-worker cell's only CPU, not code C2 handles badly. It is measured by
  change 135.5.1. This change keeps only the OSR part below.
- **Restructure the code C2 handles badly (narrowed to the OSR evidence):** long-running loops inside large methods that C2 OSR-
  compiles with profile-dependent inlining (for example the per-entry loop of
  `HashTable$WorkerPartitions.appendEntries` and `Column.resolveDenseRanges`) become small loop
  methods with cold paths moved out, so their compiled size does not depend on the early profile
  and the hot operators reach C2 (design D2).
- **Guard:** a test that compiles the restructured methods under C2 and checks their compiled size
  stays within a bound, like change 132.2's `OrderKeyJitTest` (spec delta).

## Non-goals

- JVM flags as the fix (`-XX:-UseOnStackReplacement` is evidence, not a remedy).
- Warm-up length of the benchmark (a measurement question recorded in change 135).

## Capabilities

### Modified Capabilities

- `processor/pipeline-runtime`: hot operator loops compile to bounded code independent of the
  early profile.

## Impact

- `processor` (HashTable, RunSort, OrderBySink, HashAggregate), `storage` (Column,
  ChunkedNodeGroup), JIT guard tests.
