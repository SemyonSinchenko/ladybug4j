# Design

## D1. Premise correction: definitions were already primitive

The proposal says the per-value definitions read their operands through `VectorView` getters. At
the start of this change they did not. `KernelBodyExtractor` already rejected any definition
parameter other than primitives, `MemorySegment`, `ErrorSink` and the structural access types;
of about 1,015 definition methods in the 14 `*Definitions` classes, every `MemorySegment`
parameter was the segment of a string (segment, offset, length) triple, and no body touched a
vector, view, lease or segment accessor. The per-value view reads the profiles blamed were in the
loops that call the definitions:

- the generated interpreter kernels' per-row `eval` path (the only path of 343 of 609 kernels, and
  the path of every `INDEXED` batch) re-read `Operand` fields per value, read each string's UTF-8
  offsets twice, read internal IDs through `tableIdAt`/`offsetAt`, and wrote results through
  `out.setX`;
- fused stages read each string's start and end through two calls;
- `bit`, `column`/`region` and `checkValidStateRaw` (changes 135.10, 135.11) were in the
  hand-written grouped aggregate updates (`AggregateFunction`, `AggregateEntries`).

The coordinator kept the proposal's intent (operand access belongs to loops, validated once per
batch, AGENTS.md "Validate once per batch, then loop raw") and scoped the work to those loops; an
architecture test now pins the definition property that already held (maintainer resolution of
2026-11-20: `MemorySegment` only as a string byte range, structural access unchanged).

## D2. What changed

- `DefinitionOperandArchitectureTest`: a `java.lang.classfile` scan of every compiled definitions
  class; a planted canary class is reported with its violations.
- Generated interpreter kernels: per-row loops read operands and write fixed-width results through
  locals taken once per batch; strings read their two offsets once per value; internal IDs come
  from their two component segments. 610 generated files, reproducible; generated source grew 17 %.
- Fused stages: each string's range is read once per value (`VectorOps.VERSION` 6).
- Grouped `COUNT`, `COUNT_STAR`, `SUM`, `AVG`, and `MIN`/`MAX` over `BOOL`, `INT128`, `UINT128` and
  `STRING` update one state area at a time through local copies.
- The kernel JIT guard covers `INDEXED`, string, internal-ID and fallible `+` kernels; two grouped
  loops joined the hot-loop guard's watched methods.
- `KernelLoopBenchmark` gained `eq-string`, `contains` and `id-eq` shapes.

No definition body, body fingerprint or descriptor version changed.

## D3. The per-value UTF-8 range check stays

Moving the string range check to once per batch needs every producer to validate interior
offsets. Some do not (for example `SimpleAggregateScan` writes offsets directly), and an existing
test requires a corrupt selected row to fail with its position. The check therefore stays per
value, on local copies.

## D4. Grouped overflow order

With per-area updates, when several groups of one batch overflow, the reported overflow is the
first in area order (sums before counts within an area) rather than in row order. The `SUM`/`AVG`
overflow messages are fixed texts, so only which group fails can differ. Aggregates have no
generated path yet, so no generated/scalar pair disagrees; change 135.15 relaxed first-error order.
Recorded in the hash-aggregate delta; flagged for the maintainer.

## D5. Not changed (change 136 scope)

`HashTable` probe equality and key packing, `KeyHashing`, `FixedWidthValues` order-key encoding,
`BooleanValues`, `HashJoinProbe`/`HashJoinBuild` and `AggregateWorker` still read through views.

## D6. Leaked compile threads in the `main` test JVM

The local `check` of this change failed `:main:test` on its 15-minute task timeout. `:main:test`
runs every class in one JVM; it took 512 s at HEAD and 868 s with changes 135.17 and 135.18, while
each slow class (the differential tests) took the same time on both trees in a fresh JVM. A thread
dump at 10 minutes showed 191 live threads, 155 of them `ladybug4j-compile-N`, and the VM Thread at
60-90 % CPU: an `ADAPTIVE` `CodegenBackend` starts a `CompileService` whose pool threads never time
out, about 15 test helpers built one per query and mode without closing it, and every shared-arena
close is a handshake with every live thread. The new all-modes tests of change 135.17 made the leak
large enough to matter. The helpers now close their backends after the result is drained, and a
Jupiter extension registered for every `main` test class fails a class that leaves a new compile
thread alive (bounded 2 s wait). `:main:test` now takes 399 s (sum of class times 391 s).

## D7. Measurement

All AWS c7i.4xlarge, 2026-11-21, smoke or session scope as stated; not a full benchmark.

**JMH, one host, HEAD and the change interleaved twice** (`make jmh-smoke`, GC profiler; the HEAD
tree got this change's `KernelLoopBenchmark` file for the new shapes), minimum of two runs, before
the fix in D8:

| Benchmark | Cells | Change / HEAD |
|---|---|---|
| `KernelLoopBenchmark.batch` (6 shapes x `ALL`/`INDEXED`/`BITMASK` x selectivity 10/50 x nulls 0/10) | 72 | 0.971 (`id-eq` 0.90, `lt-filter` 0.905, `contains` 0.96, `and` 1.01, `add` 1.02, `eq-string` 1.04; worst cell 1.31) |
| `GeneratedFilterBenchmark.filterOneBatch` (`contains-and-length`, 3 selections x scalar/generated) | 6 | 0.994 |

Allocation per operation was equal in every cell. Perfasm of the generated `contains-and-length`
stage (`ALL`): `StringKernels.contains` takes 70-74 % of cycles in both trees and the stage's `run0`
13 % at HEAD against 17 % with the change, at 121 +- 14 us against 129 +- 26 us per batch: no
measurable gain on the fused stage; the string search dominates.

**First gate** (kit profile `rebaseline-e`, typed `medium` subset of 62 queries, one worker,
interpreted, native in the same session, change on one host and HEAD on another, one fork): ratio
to native 1.157 (change) against 1.22 (HEAD), change / HEAD 0.948; `expr` 0.74, `u8-group` 0.76,
but grouped `SUM` over `INT32`/`INT64` 1.16-1.17 and the `e.w`/`e.x` extends 1.12-1.19. The eager
cells did not fit the phase budget.

## D8. The fix after the first gate

Attributed locally: (1) with 100 groups every entry lives in one state area, and grouping by area
made each tuple increment the same counter (a dependency chain, about 5 us per batch); one area now
uses the identity order directly. (2) The per-row `eval` method, with 16-18 parameters after the
rewrite, was no longer inlined (HEAD's had six); the generator now writes the per-row block into
each selection loop (largest generated method 1,357 bytecodes). (3) `count(*)` after the extend
calls the grouped update with one entry per batch; `COUNT_STAR` and `COUNT` take a direct path for
it. Local interleaved evidence: grouped `SUM INT64` one area 9,784 ns at HEAD, 12,256 before the fix,
6,102 after; `COUNT_STAR` 3,785 / 8,176 / 1,785; `and` `INDEXED` with nulls 8,082 / 10,580 / 6,643.

**Re-gate across two hosts** (profile `rebaseline-f`, 10 queries, interpreted and eager, one fork):
change / HEAD 1.073 interpreted and 1.016 eager, with cells that moved by up to 0.3 between the two
sessions with unchanged code paths (`d-group` 0.92 then 1.18, `u8-group` 0.76 then 1.00): host noise
of one-fork cells on two hosts is about +-20 %, too large to gate on.

**Same-host A/B** (the deciding measurement): both benchmark jars on one host, HEAD, change,
change, HEAD, interpreted, one worker pinned to one CPU, two forks per run, 20-60 s warm-up and a
5-60 s measured window per fork:

| Query | Change / HEAD |
|---|---|
| `es-extend` | 0.880 |
| `ex-extend` | 0.966 |
| `d-group` | 0.992 |
| `i32-group` | 1.016 |
| `ew-extend` | 1.024 |
| `u8-group` | 1.028 |
| `i64-group` | 1.033 |
| geometric mean | 0.990 |

The largest slowdowns (2-3 %, grouped integer aggregates) are within the spread of HEAD's own
forks (198-263 ms for `i64-group` and `u8-group`), so the interpreted path does not regress beyond
the noise rule. A 4-area microbenchmark case remains up to 7 % slower for `COUNT_STAR` and 3 % for
`MAX`; no measured query showed it.

The local `check` passes except `checkDatasetManifest` (the LSQB pins, as at HEAD) and, once,
`storage` `ScanAllocationBudgetTest` (1,040 B against 1,024 under the full parallel load; it passed
3 of 3 alone, and `storage` is unchanged).
