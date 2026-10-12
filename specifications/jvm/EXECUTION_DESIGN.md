# JVM Execution Design

**Status:** early design draft

## 1. Overview

Ladybug4j uses a graph-aware, vectorized pipeline engine. Query-specific generated stages accelerate fixed-width expression regions, while reusable physical operators handle CSR expansion, joins, aggregation, sorting, recursion, storage decoding and writes.

```text
parse → bind → optimize → physical plan → pipeline DAG
                                      ↓
                           lower/compile stages
                                      ↓
                  morsels → batches → stages → sinks
```

## 2. Prepare flow

1. Parse Cypher/GQL and retain source spans.
2. Bind labels, tables, properties, parameters and function overloads against a catalog snapshot.
3. Infer logical/physical types, nullability, volatility and errors.
4. Build a query graph and enumerate graph-aware join/expand orders.
5. Apply rewrites: pushdowns, index access, SIP, factorization, top-k and specialized graph counts.
6. Choose physical storage and operator implementations.
7. Cut the plan into a pipeline DAG at sinks/barriers.
8. Lower expression regions to StageIR and classify SIMD/islands.
9. Obtain generated or fallback stage factories from the code cache.
10. Build a prepared-plan object containing no execution-buffer references.

The catalog snapshot/version and function registry versions are recorded. Execution revalidates dependencies before use.

## 3. Physical data model

### Batch

A batch contains typed `ColumnView`s, row count, selection and optional factorization metadata. Default capacity starts at 2,048 for native differential behavior; it is a runtime configuration, not a hard-coded kernel constant.

### Internal ID

Represent a graph ID as `(tableId: u64, offset: u64)`. Prefer struct-of-arrays views for SIMD and Arrow interop, with a logical extension type at API boundaries. Dense offsets drive node-group arithmetic and masks.

### Factorized batch

A factorized batch can hold several row domains/groups and multiplicities. Packed expand output carries parent selection plus child prefix offsets. Operators declare which domains they consume and whether they require flattening.

### Materialized table

Blocking operators use off-heap factorized/row payload tables or specialized hash/sort structures. They are not required to be Arrow record batches internally, but exposed columns use the same ownership contract.

## 4. Physical operators

### Sources

- native node table scan;
- native CSR relationship/extend scan;
- primary/secondary index scan;
- Arrow/foreign scan;
- constants/parameter scan;
- materialized-table scan.

A source owns a shared morsel scheduler and worker-local scan cursor/decoder state.

### Streaming operators/stages

- filter/projection/cast;
- label filter;
- limit/skip where order semantics permit;
- packed extend consumer logic;
- semi-mask application;
- path/property lookup;
- generated stage.

### Barriers/sinks

- hash join build;
- aggregate/distinct;
- order-by/top-k;
- accumulate/materialize;
- partition/exchange;
- result collector;
- write operators.

Each sink has shared state and worker-local state with explicit combine/finalize phases.

## 5. Pipeline DAG

A pipeline is a source followed by zero or more streaming operators/stages and a sink. A sink's output can become a source for dependent pipelines.

Example:

```text
P0: scan build nodes → generated filter/key → hash-build sink
P1: scan probe/CSR expand → SIP → generated key/projection → hash-probe/result sink
```

`P1` depends on finalized P0. Independent pipelines can run concurrently. A write plan also depends on transaction ordering constraints.

## 6. Morsel scheduling

A `MorselSource` atomically assigns coarse ranges:

- native nodes: node group or sub-node-group range;
- CSR: bound-node group/range, never split one adjacency in a way that breaks required packed/ordered invariants;
- Arrow: record-batch slices;
- indexes: key/range partitions where safe.

A worker processes many execution batches within a morsel before acquiring another. Morsels are large enough to amortize scheduling and small enough for balance/cancellation.

Worker loop:

```java
while ((m = source.nextMorsel()) != null && !cancelled) {
    localSource.open(m);
    while ((batch = localSource.nextBatch(reuse)) != null) {
        stageChain.run(batch, localOutput, context);
        sink.consume(localOutput, localSinkState);
    }
}
sink.combine(localSinkState);
```

## 7. Generated stage execution

A generated stage receives prevalidated views and scratch/output buffers. It may have runtime dispatch between dense SIMD and sparse scalar paths. Non-SIMD islands execute within the stage or as adjacent stage objects but retain the same batch.

```text
data buffers
  → SIMD block (refine active bits, produce fixed-width columns)
  → scalar island (active lanes only, e.g. regex)
  → SIMD block (reuse live inputs/island output)
```

There is no Arrow export/import between these regions. `FieldVector` wrappers are created only at interop/result boundaries or by an external source adapter.

## 8. Scan execution

### Native node scan

1. acquire node-group morsel;
2. intersect MVCC visibility, deletes, semi mask and pushed metadata predicates;
3. skip empty segments before property I/O;
4. decode only projected/predicate columns for at most batch capacity;
5. run fused pushed StageIR where legal;
6. publish selection and dense internal IDs.

### CSR extend

1. consume active bound-node IDs;
2. locate directional CSR group and offset/length;
3. pack children from multiple parents up to output capacity;
4. decode neighbor IDs first;
5. apply neighbor semi mask;
6. decode requested relationship properties only for surviving ranges when practical;
7. publish parent child-slice metadata.

### External Arrow scan

Borrow source buffers when alignment, lifetime and mutability permit. Otherwise decode/cast only required columns into reusable output buffers. External batch boundaries are not assumed to equal execution morsels.

## 9. Selection and compaction

Selection remains first-class through a pipeline. Operators declare accepted forms. The runtime/codegen cost model chooses:

- retain bitmap for dense filters;
- use indexed positions for sparse graph/property lookup;
- compact only before a consumer that benefits enough (sort/hash build, external API, dense SIMD chain);
- preserve stable order when required.

Compaction is instrumented as a byte copy with a reason. Hidden compaction inside adapters is prohibited.

## 10. Join execution

### Graph expand

Use CSR extend rather than hash join whenever the pattern has a bound endpoint and native adjacency is available.

### Hash join

- build pipeline creates worker-local partitions/tables;
- combine/finalize publishes immutable probe structure;
- optional SIP masks are populated before probe scans;
- generated stages fuse build/probe key expressions and hash calculation;
- probe emits factorized matches when possible rather than repeating all payload.

### Intersect join

For multiple sorted adjacency constraints, use sorted intersection instead of independent expand plus hash joins. Scalar/galloping/SIMD variants are chosen by list-size ratio.

Join type semantics (inner/left/mark/count) remain in reusable operators, not ad hoc templates.

## 11. Aggregation, distinct, sort and top-k

- Simple aggregates keep worker-local scalar/vector reduction state.
- Grouped aggregates use local hash tables and a combine pipeline.
- Distinct uses dedicated key tables/sets.
- Sort builds local encoded-key runs, spills under memory pressure, then merges.
- Top-k uses bounded local/global structures instead of complete sort.

Generated stages fuse expressions, validity normalization and key/hash encoding before these sinks. They do not attempt to fuse through shared mutable sink internals.

## 12. Recursive/path execution

Recursive expand/frontier mutation is a specialized operator with reusable graph kernels, visited sets and path-semantic enforcement (walk/trail/acyclic/shortest). Code generation may accelerate predicates and property expressions applied to frontier batches, but the traversal state machine remains explicit.

Specialized reachable/count operators should be selected when output rows are unnecessary.

## 13. Parallel state model

Every operator separates:

- immutable plan/configuration;
- execution-global shared state;
- worker-local mutable state;
- batch-local scratch.

No generated stage stores worker state in static fields. Shared structures use partitioning/atomics at coarse granularity. Profiling counters are local and merged to avoid per-row contention.

## 14. Memory pressure and spilling

A query memory governor accounts for Arrow allocator bytes, Arena owners, page pins, hash/sort state and result buffers. Operators have reservations and revocation/spill hooks.

Spill candidates:

- hash partitions;
- aggregate partitions;
- sort runs;
- accumulated factorized tables.

Execution batches and generated-stage scratch are bounded and normally not spilled. Native allocation failure must become a query error/managed spill attempt, not an eventual JVM OOM after untracked off-heap growth.

## 15. Compilation lifecycle

Prepared plans hold StageIR and stage factories. Depending on policy:

- execute scalar immediately;
- enqueue compilation;
- swap factory for future executions after verification;
- never replace a stage halfway through one execution.

A compile failure records diagnostics and uses fallback unless semantics cannot be implemented. Code cache eviction affects future instantiation, not running stage objects.

## 16. Transactions

Read execution captures a transaction/snapshot and threads it through scans/lookups. Visibility becomes selection. Write transactions use local node/relationship storage and undo information; commit serializes a local WAL and publishes only after durability.

Future durable compatibility phases must follow a target-specific normative recovery specification derived from the pinned Ladybug source and golden fixtures. `LADYBUG_WAL_SPECIFICATION.md` documents a newer source baseline and is research input only for the initial `v0.21.1` roadmap. The query runtime never treats Java object publication as durable commit. Checkpoint is a separate coordinated operation with write gates, shadow flushes, WAL marker and recovery-safe cleanup.

## 17. Results

Three result modes:

- **streaming Java rows:** adapter over batches; row objects created only on demand;
- **Arrow:** transfer/retain Arrow-compatible output buffers zero-copy;
- **graph CSR:** return dense `indptr` plus flat/chunked neighbor/property arrays when plan invariants permit.

Result ownership transfers to `QueryResult`, which is `AutoCloseable`. Query-scope memory can close immediately after transfer. Ordering metadata determines whether parallel chunks can be returned directly or need deterministic merge.

## 18. Cancellation and errors

A query has one cancellation token. Sources check between page/batch operations; generated blocks check every configured number of rows; long islands and graph loops check internally.

The first failure:

1. atomically cancels sibling tasks;
2. records the root exception and source expression/operator;
3. drains/joins workers;
4. closes local batches and sink states;
5. rolls back write transaction if active;
6. returns no partially owned result unless streaming API explicitly defines prior batches as consumed.

## 19. Profiling

Collect wall time and summed CPU separately. Per operator/stage:

- input/output/selected rows;
- batches/morsels;
- bytes read/decompressed/copied/written;
- SIMD versus scalar rows;
- island rows;
- hash collisions/spill bytes;
- compile/cache timings;
- native high-water and allocations.

`EXPLAIN ANALYZE` associates generated blocks with their physical pipeline and shows graph/factorization boundaries.

## 20. Execution correctness invariants

- output rows are within batch capacity;
- every selected row has initialized required outputs and correct validity;
- selection positions are ordered/unique unless an operator explicitly allows otherwise;
- packed parent offsets start at zero, are monotonic and end at child count;
- buffer leases remain alive for all accesses;
- one writer per output region;
- source ordering claims are explicit;
- blocking sink finalize occurs after all local combines;
- compiled and scalar stage semantics are identical;
- no recovery/write path mutates durable files before validation and required sync ordering.

## 21. Original experimental implementation slice

This slice remains a useful end-to-end test shape, but the normative OpenSpec roadmap uses a native-storage-first sequence and defers broad hash join. Implement it when its prerequisite OpenSpec stages are available rather than using it to reorder those stages:

```text
in-memory Arrow node table
 → scan morsels
 → nullable int64 comparison
 → scalar regex island
 → int64 projection
 → COUNT/SUM or Arrow result
```

In the original experimental sequence, native read-only node pages and one-hop CSR followed this slice, with hash join and factorization preceding broader language coverage. The normative roadmap instead brings native pages, CSR, and factorization forward and leaves broad hash join as a placeholder because the pinned workload does not require it. Either sequence must validate the memory/codegen concept without making database writes the critical path.
