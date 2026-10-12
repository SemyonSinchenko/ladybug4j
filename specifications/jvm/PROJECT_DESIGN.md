# Ladybug4j Project Design

**Status:** early architecture concept
**Target:** a Java graph database that can eventually interoperate with the pinned Ladybug format while experimenting with query-specific Vector API code generation

> **Implementation authority:** `openspec/README.md` and its ordered proposals are normative for the initial implementation. This document defines architectural intent. OpenSpec's native-shaped module names, `ValueVector`/`DataChunk`/`ResultSet` mapping, `v0.21.1` source baseline, and native-storage-first delivery order supersede the provisional names and phase order below.

## 1. Vision

Ladybug4j combines:

- graph-aware Cypher/GQL planning;
- Ladybug-compatible graph storage and recovery;
- Arrow-compatible off-heap column buffers;
- Java Foreign Function & Memory (FFM) lifetime control;
- Vector API kernels;
- Janino-generated, query-specific fused stages.

The differentiator is not “Arrow plus SIMD.” It is preserving graph-native operators (CSR extend, factorization, SIP and specialized counts) while fusing the relational/fixed-width work between unavoidable boundaries.

## 2. Design principles

1. **Correctness before compatibility, compatibility before writes.** Begin with inspectors and read-only execution. Do not emit a WAL/database that native Ladybug might accept incorrectly.
2. **One physical buffer model per batch.** Arrow-compatible buffers are also the kernel buffers; no Arrow → private SIMD array → Arrow copy cycle.
3. **Lifetime is explicit.** Every off-heap buffer has one owner scope and clear borrow rules. GC must not determine native memory lifetime.
4. **Planning precedes vectorization.** Parse trees do not decide SIMD. Bind types, optimize the graph plan, establish null/error semantics, then lower stages.
5. **Scalar is a required backend.** Every generated vector kernel has a semantically identical scalar path for tails, sparse selections and unsupported CPUs/operators.
6. **Graph structure is first-class.** CSR scans, dense internal IDs, packed expansions and factorized intermediates must not be flattened into generic Arrow tables prematurely.
7. **Generated code is disposable.** Cache keys include every semantic/configuration input; storage/catalog state remains independent of generated classes.
8. **Measure allocations and compile latency.** Throughput alone can hide unbounded native memory or a JIT/code-cache problem.

## 3. Scope

### Initial scope

- documented, tested Ladybug database-header and WAL framing for the pinned target; read-only shadow parsing remains deferred in the initial OpenSpec roadmap and any shadow artifact causes normal open to refuse;
- read-only native database inspection;
- a Cypher subset sufficient for scans, filters, projection, one-hop expand, aggregate and limit;
- a typed logical/physical IR;
- Arrow-compatible batch buffers with FFM views;
- scalar and Vector API fixed-width kernels;
- Janino stage generation and caching;
- in-memory/native-read-only execution before durable Java writes.

### Deferred

- every Cypher/GQL feature;
- every nested type and extension;
- distributed execution;
- arbitrary Java UDF vectorization;
- cross-endian/native-ABI database portability;
- writable Ladybug compatibility before crash-injection and native cross-open tests pass.

## 4. Proposed modules

These are responsibility groups, not the normative Gradle subproject names. See the native-shaped module map and dependency rules in `openspec/README.md`.

```text
ladybug4j-parent
├── language-ast          immutable parsed AST and source locations
├── language-parser       generated grammar adapter
├── binder                names, catalog binding, overloads, type/nullability inference
├── logical-ir            query graph and logical operators
├── optimizer             rewrites, cardinality, join order, factorization, SIP
├── physical-ir           pipelines, exchanges/sinks, batch schemas
├── storage-format        primitive native serializer, headers, pages, codecs
├── storage-wal           WAL records, checksums, replay planning, crash-safe protocol
├── storage-engine        buffer manager, MVCC, catalog, node/rel tables, CSR
├── memory                Arrow/FFM ownership and Batch abstractions
├── kernels-api           descriptors, scalar semantics, generated-stage ABI
├── kernels-scalar        reference implementations
├── kernels-vector        Vector API templates and feature tests
├── codegen               lowering, source generation, Janino, cache
├── execution             pipeline scheduler and operators
├── arrow-interop         Arrow import/export/C Data helpers
├── api                    embedded Java API, prepared statements, results
├── cli-tools              format/WAL inspector and diagnostics
└── compatibility-tests   native fixtures, differential and crash tests
```

Keep format code independent of Apache Arrow. Recovery must be usable before the query engine/Arrow allocator is initialized.

## 5. Core interfaces

```java
interface Batch extends AutoCloseable {
    BatchSchema schema();
    int rowCount();
    Selection selection();
    ColumnView column(int ordinal);
    BufferLease lease();
}

interface Stage {
    StageResult run(Batch input, Batch output, StageContext context);
}

interface SourceOperator {
    Morsel nextMorsel();
    Batch nextBatch(Morsel morsel, BatchReuse reuse);
}

interface SinkOperator {
    LocalSinkState newLocalState();
    void consume(Batch batch, LocalSinkState local);
    void combine(LocalSinkState local);
    void finalizeSink();
}
```

`ColumnView` exposes typed data/offset/validity `MemorySegment`s and logical metadata. Arrow vectors are adapters around these views, not the mandatory internal API of each generated expression.

## 6. Architecture layers

### Language and binding

Reuse/port the Ladybug grammar only under its applicable license and track grammar provenance. The binder resolves labels, relationship directions, properties, functions, parameters and types. GQL compatibility should be represented as language-front-end differences over a shared bound IR, not conditionals inside kernels.

### Logical optimization

Required early rules:

- predicate/projection/limit pushdown;
- index selection;
- graph join-order enumeration;
- one-hop expand rather than generic join;
- factorization and flatten placement;
- SIP/semi-mask insertion;
- top-k and specialized count/degree/reachability rewrites.

### Physical planning

Physical planning chooses storage paths, directional CSR, source morsels, hash/intersect joins, sink boundaries and output representation. It annotates expression regions with vectorization facts but does not generate code yet.

### Stage lowering/code generation

Lower each pipeline into `StageIR`. Partition it into SIMD blocks and non-SIMD islands. Generated code uses kernel templates and direct typed buffer views. See `CODEGEN_CONCEPT.md` and `KERNELS_CONCEPT.md`.

### Runtime

The runtime schedules pipeline DAGs, creates per-worker local state, leases reusable batches, and coordinates blocking sinks. Compilation can occur during prepare or asynchronously after interpreted warmup, but one query execution must use one semantically stable plan version.

### Storage/recovery

Native pages remain native Ladybug pages, not Arrow IPC. Scans decode selected native segments into Arrow-compatible execution buffers. A future Java-native storage version could be zero-copy Arrow-oriented, but that is separate from Ladybug binary compatibility.

## 7. Compatibility strategy

The following is the broad conceptual ladder. The normative initial roadmap refines it into separate F0, W0, F1, I0, F2-HASH, F2-ART, and Q1 claims so format, WAL, rebuilt indexes, and native index compatibility cannot be conflated.

Compatibility is split into explicit levels:

- **L0 inspect:** parse/validate headers, WAL framing/checksums and page references;
- **L1 logical read:** decode catalog/table metadata and all required codecs;
- **L2 query read:** execute read-only queries on native files;
- **L3 recover:** replay a native WAL in memory and verify results, without mutating files;
- **L4 durable recover/checkpoint:** Java recovery output opens natively after crash tests;
- **L5 write:** Java DML/DDL WAL and checkpoints are natively readable and vice versa.

Each release advertises the exact source commit/storage versions and levels it supports. “Compatible” without a level and pinned version is prohibited.

## 8. Delivery phases

This is the original experimental sequence. The initial implementation follows OpenSpec's ordered, native-storage-first changes; in particular, the ownership feasibility spike moves into OpenSpec stage 01 while production memory implementation remains stage 05.

### Phase A — feasibility harness

- pin a JDK/Arrow/Janino version matrix;
- prove Arrow buffer → `MemorySegment` view → Vector API → same Arrow buffer with no data copy;
- benchmark dense/sparse/null-heavy kernels;
- record native and heap allocation counts;
- prove generated classes can access the Vector API under the chosen module flags.

### Phase B — format oracle

- build `ladybug4j format inspect` and `wal inspect`;
- generate fixtures from the pinned C++ build;
- differential-test primitive serializers/checksums;
- flatten transitive catalog/metadata schemas.

### Phase C — in-memory query engine

- parser/binder and small logical IR;
- scan/filter/project/aggregate/hash join/one-hop CSR;
- scalar reference runtime;
- differential results against native Ladybug.

### Phase D — generated fixed-width pipelines

- StageIR and capability analyzer;
- SIMD blocks separated by scalar islands;
- Janino cache, explain output and fallback;
- fuzz scalar versus generated semantics.

### Phase E — read-only native storage

- native column codecs, node groups, CSR and visibility;
- projection/predicate pushdown and morsels;
- indexes and statistics.

### Phase F — transaction/recovery compatibility

- MVCC/local storage;
- WAL decode/replay;
- shadow checkpoint protocol;
- native/Java cross-open and exhaustive crash injection;
- only then enable writes by default.

## 9. Testing strategy

- **semantic oracle:** scalar kernels and a simple row interpreter;
- **differential:** scalar vs vector, generated vs non-generated, Java vs native Ladybug;
- **property tests:** null masks, selections, overflow, NaN/signed zero, UTF-8 and nested offsets;
- **format golden tests:** byte exact in both directions;
- **crash tests:** kill at each WAL/checkpoint filesystem action;
- **leak tests:** Arrow allocator at zero, all leases closed, arenas invalid after query;
- **performance gates:** compilation latency, cache hit rate, rows/s, bytes read, bytes copied, allocation/op and peak RSS.

Every generated stage should be printable in `EXPLAIN CODEGEN`: input schema, selected species, blocks/islands, materialization points, scalar fallback reason and cache key.

## 10. Major risks

| Risk | Mitigation |
|---|---|
| Native format is ABI/source-defined | pin versions; generated schema inventory; reject unknowns |
| Arrow ownership and Arena lifetimes conflict | central lease abstraction; never let two owners free one address |
| Vector API remains incubating/version-sensitive | one JDK baseline; hide API behind generated-kernel ABI |
| Janino compile latency/code cache | stage granularity limits, normalized cache keys, interpreted warmup |
| Sparse selection makes SIMD slower | density cost model and scalar/gather fallback |
| Variable-length/nested operations allocate | islands, two-pass sizing, pooled builders |
| Query fusion destroys factorization | factorized physical IR before stage lowering |
| Java cannot match native recovery ordering | filesystem capability abstraction and crash-injection suite |
| GC hides native retention | explicit close, leak detector and allocator telemetry |

## 11. Initial decisions

- Target a current LTS/non-preview-capable JDK chosen after the feasibility matrix; Vector API still requires its module flag.
- Use Janino as the first source compiler, behind a `StageCompiler` interface so javac/bytecode generation can replace it.
- Use Apache Arrow Java for public interchange and compatible buffer layouts, but do not expose `FieldVector` inside every kernel.
- Treat FFM `Arena` as a lifetime tool, not automatically as the allocator for Arrow-owned memory.
- Keep batch capacity configurable; use 2,048 initially for differential behavior, benchmark larger SIMD-friendly capacities later.
- Never compile user text into Java identifiers/source. Generated source is built solely from validated typed IR and fixed templates; values are passed through constant pools/context.

## 12. Success criteria for the experiment

The concept is promising only if a representative workload demonstrates all of:

- no copy at Arrow/kernel stage boundaries for fixed-width columns;
- bounded, explicitly released off-heap memory;
- generated stages outperform the scalar/vector-at-a-time baseline after amortizing compile cost;
- graph plans retain CSR/factorization/SIP advantages;
- generated and scalar semantics are differential-test identical;
- format tooling can reject unsupported/corrupt native files safely.
