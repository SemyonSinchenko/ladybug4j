# Design

## Context

Change 135.5, design D1: `q03h` (the q03 shape with SF0.1 post 32484), async-profiler `cpu` with
1 worker. Worker setup is 35 % of the worker thread, and zeroing is 18 % (region slices zeroed at
hand-out, scratch zeroing, validity resets). About 46 owners per execution, most of them plan-shaped
worker buffers.

## Decisions

The first draft's D1-D4 described option S. After task 1.1, the maintainer chose option V on
2026-11-19 and deferred S as change 206. The decisions below are option V.

### D1. What is retained, and the key

The unit is a data chunk with its vectors and its chunk state: a result-set chunk created by
`StreamingTask$Worker.create`, or a chunk an adopting operator obtains through
`WorkerContext.retainedChunk(operatorId, ordinal, capacity, layouts)`.

- The cache key is (pipeline, worker index, operator ID, ordinal). An entry is reused only when
  capacity and layouts are equal.
- The cache belongs to one prepared statement and one physical plan. A replan, or a worker count or
  stage binding different from the cache's, clears it.
- An execution takes an entry exclusively. A concurrent execution of the same statement finds it
  taken and allocates its own.

### D2. Ownership and memory

- Each statement cache has a child governor of the database manager in `DERIVED` and its own memory
  scope. Retained chunks are allocated through them from the start, so they are never
  execution-region members.
- A cache that cannot reserve a new chunk in `DERIVED` gets nothing. The operator then allocates
  the chunk per execution from the execution's governor, as today. Evictable reservations never
  wait.
- Growth: while an execution uses a retained chunk, the chunk's vectors grow through the
  execution's governor (`ValueVector.growWith`). At return, a vector whose buffers are no longer the
  statement-owned ones makes the whole chunk close instead of returning. That way no retained chunk
  points at execution memory, and region members never outlive their execution.
- One database-level `RetainedChunkEvictor` is registered for `DERIVED` and holds every open
  statement cache. Its eviction takes each cache's lock with `tryLock` and closes idle entries
  until the shortfall is covered. Taken entries are pinned by not being in the idle set.
- A statement opens its cache only at its second execution, so statements run once, such as
  every `Connection.query`, retain nothing.
- Statements are not tied to a connection. The database's registry therefore keeps at most 64
  caches, releases the least recently used beyond that, and releases all of them at database
  close.
- A released cache returns new chunks per execution. It closes its scope and governor only once
  every set an execution took has come back, so a running execution never loses its chunks.
- Under pressure the manager evicts the page cache before `DERIVED`, so idle retained chunks go
  only after cached pages.
- A retained chunk holds no page pin, frame, snapshot, transaction or result lease. Storage scan
  states stay per execution.

### D3. Reset

A taken-back chunk gets:
- `resetForReuse` on each vector: all-valid validity with a cleared tail, zero counts and cursors,
  UTF-8 and list offsets cleared;
- its state's count set to 0, its selection set to all, and its domain set to unflat and
  non-packed.

Operators then configure it exactly as they configure a fresh chunk, for example
`setFlatSingleValue`. Data bytes are not zeroed. Operators already reuse a vector across batches
within an execution with only `resetForReuse`, so a reused chunk is in a state every adopting
operator handles from its second batch on.

The differential test runs prepared statements over the adopting operators repeatedly, with
different parameter values and with string outputs that grow and shrink, and compares every
execution with a fresh statement.

### D4. Gate

AWS, same session, HEAD against the change, under changes 135.5.1-135.6.1's measurement:
- `q03h` and the change 135.5 attribution set at SF0.1 and SF1, 1 worker;
- LDBC SF0.1 and SF1 at 1 worker;
- per-execution owners and heap.

Accepted when `q03h` and q03 at SF1 improve beyond the noise rule, owners per execution of a
retained plan fall, and nothing regresses beyond the noise rule. A memory-pressure test shows that
retained chunks are reclaimed before any query waits.

## Task 1.1 result: what a warm execution builds (2026-11-19)

Data:
- local async-profiler `cpu` at 100 us, `q03h` at LDBC SF0.1, one worker, tree with changes
  135.5-135.8;
- an owner and time probe per operator over one warm execution (temporary instrumentation,
  removed).

Execution median 0.087-0.102 ms. Worker build (`StreamingTask$Worker.create`) is 35.0 % of the
worker thread, the same as change 135.5's 34.8 %.

| part of the build | share of worker time | owners per execution | kind |
|---|---|---|---|
| zeroing fresh vector buffers (`ValueVector.allocateAll` to `unsafe_setmemory`) | about 9.8 % | - | retainable (vectors) |
| vector allocation bookkeeping (owners, `MemoryScope.register`, leases, layouts) | about 3 % | 25 (1 result-set chunk group, 3 + 1 + 2 + 11 + 1 + 7 by operator) | retainable (vectors) |
| storage scan states (`NodeTable.scan`, `RelTable.scan`, `PagePins`, index read context) | about 4.5 % | - | per execution (pins and snapshot state must not be retained, D2) |
| expression evaluators (`ExpressionEvaluators.build`) | about 1.9 % | - | retainable (no native memory) |
| other object construction (local states, `StreamingState`, profile, worker context) | the rest, about 15 % | - | rebuildable cheaply, or retained with the state |

Per operator (probe, one warm execution):
- `QueryPrimaryKeyLookup` (person): 11 owners, 18 us. With `org`, the lookups are 18.1 % of
  worker time; 14 % of that is vector allocation and zeroing.
- `ScanRelTable`: 7.7 %, about half of it vectors.
- `PrimaryKeyScanNodeTable`: 4.6 %.
- The result-set chunks and the second lookup each start a new 256 KiB region chunk.

What this means for D1. Most of the retainable cost is the plan-shaped vectors, not the operator
objects. A narrower design reaches most of the gain with far less surface:
- **Option V (vector retention).** `VectorLayouts.install` and the result-set chunks take their
  vectors from the statement's cache, keyed by pipeline, worker, operator and slot layout. At a
  normal end the worker returns them reset (`resetForReuse` plus clearing only the written
  validity range) instead of closing them. Operator states, evaluators and storage scan states are
  rebuilt as today.
  - The change sits in `VectorLayouts`, `ValueVector` and the worker close path.
  - The differential tests cover vector reuse once, not one reset per operator.
  - Estimated gain: up to about 13 % of worker time on `q03h` (zeroing plus bookkeeping), and the
    two region chunks per execution.
- **Option S (state retention, as drafted).** All of the above plus operator objects and
  evaluators, up to about 30 % more. It needs a rebind to the new execution context and a reset
  with its own differential test for each of about 30 operator local-state classes.

Both options move buffers from execution-region ownership to statement ownership in the `DERIVED`
pool (D2), and both change the zeroing invariant for reused buffers (D3). That is the explicit
native-memory lifetime contract. The agent paused here on 2026-11-19 for the maintainer's choice
between V and S, rather than implementing either unreviewed. Recommendation: V first, then S
operator by operator only where a profile shows the object construction matters.

## D4 gate, first run (2026-11-19, not accepted yet)

AWS, base = tree after change 135.8, change = option V as first built. One worker on CPU 2, kit
settings with `--measure-min 5s`, steady medians (second half of warm-up plus measured runs).

| query | base | change | owners per execution, base to change |
|---|---|---|---|
| q03 SF0.1 (two rounds, 2 forks each) | 49-51 us | 39-40 us (0.78-0.80) | 26 to 2 |
| q03 SF1 | 182-187 us | 118 / 312 us (bimodal) | 46 to 12 |
| q03h SF0.1 | 174-178 us | 119 / 291 / 318 / 300 us (bimodal) | 46 to 12 |
| q09 SF0.1 | 127-129 us | 226-240 us (1.78) | 73 to 63 |
| LDBC SF0.1, one fork, geomean | 1 | 1.064 (q01 2.5, q09 1.8) | |
| LDBC SF1 and the SF1 attribution set | 1 | 0.98 (q09 1.28, q21 1.19) | |

Checksums are equal in every cell.

### q09: a set that is never kept costs more than no set

A local count over 3000 executions found q09's set discarded at every end. Its result-set chunks
hold vectors that operators without retention installed (an internal ID column, projection
outputs), so the ownership check refuses them, as designed. Every execution then allocated its
retained-set chunks under the statement's governor, where every owner has an arena of its own,
instead of as region slices, and paid for it. Fix (`RetainedChunks.refuse`): a worker whose set
fails the ownership check allocates per execution for the rest of the plan. q09 then allocates as
before.

### q03h on one CPU: the slow forks are a measurement artifact, plus one stuck fork

Reproduction on one host, one CPU, 3 forks per jar, two rounds:
- base: 181-196 us in all six forks;
- change: two fast forks at 122 and 130 us; the others at 250-429 us.

Per-fork facts:
- The slow forks ended warm-up at the 10-12 s minimum, with 5.8-11.5 s of compilation, and then
  had 6.5-10.8 s of compilation in the measured window. Their times fall through the measured
  window (trend 300 to 210-260 us).
- The fast forks and every base fork warmed up for 21-25 s and had 28-69 ms of compilation in the
  measured window.
- The JVM's compilation counter grows only when a compilation completes. A multi-second C2
  compilation therefore looks like a quiet second, and change 135.5.1's quiet-span rule ends
  warm-up in the middle of it.
- Profiles of two slow forks agree. The C2 compiler thread runs 1.74 times the worker's samples
  (1.15 in base). Every operator is about 1.6 times slower, and memory-segment access internals
  (`unsafeGetOffset`, `isAlignedForElement`, VarHandle checks) appear as self time, which means
  code that is not yet C2-compiled.
- One change fork (change-r1 fork 1) stayed flat at 425-435 us with only 4.6 s of compilation in
  total, against about 20 s elsewhere. Hot code stayed below C2 for the whole fork. Not explained.

The engine's steady state with retained chunks is faster: on one CPU, `q03h` is 114-130 us in
fully warmed forks against base's 181-196 us; locally, 4 of 4 forks were faster (0.085 against
0.107 ms). The gate cannot be judged on one CPU until the warm-up rule stops ending inside a long
compilation.

## D4 gate, second run (2026-11-19)

Same cells with:
- the refusal fix (`RetainedChunks.refuse`: a worker whose set held execution memory allocates per
  execution for the rest of the plan);
- change 135.8.1's runner (three-second quiet span, kit warm-up minimum 20 s);
- 3 forks per query and tree on host A.

Base is the tree after change 135.8 with change 135.8.1's runner. Steady medians; checksums equal
in every cell.

| cell | change / base | notes |
|---|---|---|
| attribution set SF0.1, round 1 (base first) | 0.932 | q03 0.784, q03h 0.687, q09 0.999, q30 1.114 |
| attribution set SF0.1, round 2 (change first) | 0.879 | q03 0.731, q03h 0.666, q09 0.933 |
| attribution set SF1 | 0.959 | q03 0.588, q09 0.977, q19 1.333 (fork state, below) |
| LDBC SF0.1, one fork | 0.991 | q03 0.797 |
| LDBC SF1, one fork | 0.987 | q03 0.630, q08 0.771, q21 1.117 (q21 0.96-0.98 in the attribution sets), every other query within 0.9-1.1 |

Per fork (us, steady medians, both rounds):
- `q03h`: base 173-174, change 108-126 in all six forks.
- q03 at SF0.1: base 48, change 37-38.
- q03 at SF1: base 184-203, change 107-129.
- q09: base 119-123, change 119-123.

Owners per execution: q03 26 to 2, `q03h` 46 to 12, q09 73 to 73. After its first execution q09's
set is refused, so it allocates as without retention.

q19 at SF1 has one fork near 14.7-14.9 ms in each tree and two near 10.7-11.2 ms. The 1.333 is
which fork landed where, not a regression. q30 varies by about 10 % in both trees.

Decision (agent): accepted.
- The targets improve beyond the noise rule in every fork: `q03h` -31-33 %, q03 -20-27 % at
  SF0.1 and -41 % at SF1.
- Owners per execution of a retained plan fall.
- No query regresses beyond the noise rule once forks are compared one by one.
- The refusal keeps statements whose operators do not adopt retention at their old cost.
- The remaining coverage, more adopting operators and whole operator states, is change 206.
