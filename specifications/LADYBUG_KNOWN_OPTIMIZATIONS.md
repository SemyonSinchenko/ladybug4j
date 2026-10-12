# Ladybug Execution Model and Known Optimizations

**Status:** source analysis at commit `213d9036b32aa9efb48be6af607e1d6a18459cbd`  
**Purpose:** explain mechanisms that plausibly account for performance; this is not a benchmark report

> **Roadmap warning:** the initial OpenSpec implementation targets Ladybug tag `v0.21.1`, not the newer commit analyzed here. Treat these mechanisms as architectural research inputs. Revalidate class locations, contracts, optimizer passes, statistics, and behavior against the pinned tag before mirroring them or claiming equivalence.

## 1. Executive summary

Ladybug is fast because its execution and storage models are graph-aware and batch-oriented at the same time. The central advantages are not one SIMD loop:

1. relationships are stored as CSR adjacency, so an extend is a bounded contiguous lookup rather than a generic join;
2. operators process typed vectors (normally 2,048 values) and pass selection vectors instead of materializing filtered rows;
3. the planner controls flattening/factorization and can keep one-to-many graph results compact;
4. pushed predicates, projected columns, zone maps, compression metadata, and semi masks avoid work below the expression layer;
5. pipelines run in parallel over dynamically assigned morsels;
6. specialized rewrites replace common graph-shaped plans with direct count, degree, reachability, intersect, index or top-k operators;
7. sinks use local state and parallel build/merge paths for joins, aggregation, sorting and result collection.

The current engine is **vector-at-a-time but mostly interpreted**: physical operators call expression-evaluator trees and pre-instantiated C++ template kernels. There is no query-specific whole-stage code generation in the inspected source, and no basis for claiming that all arithmetic kernels use explicit SIMD. This creates the opportunity for the proposed Java/Vector API design, but also sets a high bar: it must retain Ladybug's graph/storage and planning wins rather than replacing only scalar loops.

## 2. End-to-end execution

```text
Cypher text
  → ANTLR parse tree
  → transformed AST
  → binder (catalog resolution, types, properties, functions)
  → query graph and logical alternatives
  → cardinality/cost-based join-order planning
  → logical rewrite pipeline
  → factorized logical plan
  → physical operator tree
  → sink-separated pipelines/tasks
  → per-worker operator-tree clone + reusable ResultSet
  → pull batches from source through operators into sink
```

`QueryProcessor::decomposePlanIntoTask` cuts the physical tree at sinks. Build-side child tasks are dependencies and are scheduled before their consumers. Inside a task, a worker clones the operator tree, acquires/reuses a per-thread `ResultSet`, and repeatedly executes the sink's child. Global state is shared by clones; local state is per worker.

This is pipeline execution, but not generated whole-stage execution. Virtual calls and evaluator dispatch remain at batch/operator boundaries.

## 3. Vectorized in-memory model

### 3.1 ValueVector and DataChunk

A `ValueVector` stores one logical type in a fixed-capacity typed buffer, normally 2,048 values, plus a null mask and auxiliary buffers for strings/nested values. Vectors belonging to a `DataChunk` share `DataChunkState` and its `SelectionVector`.

A selection is either:

- static contiguous positions (cheap unfiltered path), or
- a dynamic array of selected row positions.

Filters compact positions, not values. Downstream kernels iterate only selected positions. Projection evaluators can publish their result vectors directly into the `ResultSet`; they do not need row objects.

### 3.2 Flat/unflat and multiplicity

`DataChunkState` distinguishes flat from unflat groups. `ResultSet` also tracks multiplicity. This allows a value that is logically repeated across a one-to-many result to stay represented once until a flattening/materialization boundary. Projection can multiply multiplicities for discarded groups instead of enumerating tuples.

This factorized representation is particularly valuable for graph patterns, whose intermediate cardinality can explode while many bindings remain shared.

### 3.3 Typed function kernels

At bind time, scalar functions resolve to typed function pointers built from C++ templates (`UnaryFunctionExecutor`, `BinaryFunctionExecutor`, and select variants). This avoids runtime type switching per value. Boolean functions may provide a direct `selectFunc` that updates a selection vector without first materializing a boolean result vector.

Remaining costs include evaluator-tree walking, function-object dispatch, one loop per expression, intermediate buffers, and branches for selection/null shape. These are the natural targets for fusion/code generation.

## 4. Graph-native physical storage

### 4.1 Node tables

Node offsets are dense within a table and map arithmetically to node groups. Native node tables are horizontally divided into default 131,072-row groups; each property is columnar. Within a group, persisted and recent chunks are scanned in batches of up to 2,048 rows.

Dense IDs make these operations cheap:

- node group: `offset >> NODE_GROUP_SIZE_LOG2`;
- offset in group: low bits;
- semi-mask and visibility addressing;
- direct property lookup after an adjacency scan.

### 4.2 Relationship tables as CSR

For each configured direction, relationship data is grouped by the bound node. CSR offset/length columns identify a bound node's contiguous adjacency list; neighbor IDs and relationship properties are aligned columns. An extend therefore performs:

```text
bound node ID → node group → CSR offset/length → contiguous neighbor/property scan
```

This avoids building/probing a generic join structure for ordinary traversals and gives excellent locality. Forward and backward copies, when present, trade storage for fast traversal in either direction.

Ladybug also maintains persistent/in-memory CSR sources and can merge/checkpoint them. Packed CSR density and leaf-region constants indicate additional effort to preserve locality as adjacency is updated.

### 4.3 Compression and block skipping

Column segments carry compression metadata and min/max bounds. Supported encodings include:

- constant;
- integer bit packing;
- boolean bit packing;
- ALP floating-point compression with exception storage;
- uncompressed fallback.

Nulls are separate bit-packed columns. Constant values consume no data pages. Column predicates can use chunk metadata to avoid scans, and filtered reads can skip page/range work that contains no selected positions. Projection pushdown means unneeded properties are never loaded.

## 5. Factorization and packed graph expansion

The optimizer removes old factorization structure before general rewrites and reconstructs it afterward. `FlattenResolver` introduces flattening only where an operator needs flat input.

`PACKED_EXTEND` can scan children for multiple parents into one output vector. `PackedChildSlices` records a parent selection and prefix-sum child boundaries rather than repeating parent bindings for every edge. Its lifetime is deliberately batch-local so no ownership/copy is required.

This is an important optimization to preserve in a Java engine. A conventional Arrow table in which every edge output repeats every parent property can lose the benefit even if each expression is SIMD-fast.

## 6. Scan and traversal fusion

The physical mapper recognizes a node scan feeding a single-label/single-direction relationship extend. Depending on required properties/backend it can:

- generate bound IDs directly rather than execute a separate node-scan operator;
- absorb the source node scan into the relationship scan;
- fuse source-property scanning for supported external storage;
- emit packed multi-parent adjacency output.

This removes an operator handoff and avoids materializing a stream of bound nodes merely to consume it immediately in CSR lookup.

## 7. Sideways information passing (SIP)

Hash-join SIP inserts semi-mask producers and consumers. Masks are compressed Roaring bitmaps over dense node offsets. Depending on estimated cardinalities, information can flow build-to-probe or probe-to-build.

For a node-table scan the mask is applied before property I/O. Empty vector ranges can skip column reads entirely; non-empty ranges become a selection vector used by compressed readers. Neighbor masks can also filter extend output.

This is more powerful than a post-scan SIMD predicate: it prevents pages/segments from being read or decompressed. The planner uses a ratio threshold (`PlannerKnobs::SIP_RATIO`) to avoid spending more on accumulation/mask construction than it saves.

## 8. Morsel-driven parallelism

Native node scans assign node groups dynamically through a shared atomic counter. Arrow/external tables may use smaller backend-specific morsels. Each worker keeps local scan/operator state while sources and sinks coordinate through shared state.

Benefits:

- dynamic load balance when group densities differ;
- cache-friendly work units larger than one vector;
- no centralized tuple queue between every operator;
- scalable local hash-table/aggregate/sort construction followed by merge/finalize stages.

A nuance for a reimplementation: 2,048 is the execution batch, not always the scheduler morsel. Native morsels are often entire 131,072-row node groups and produce many execution batches.

## 9. Join ordering and cardinality

The planner enumerates query-graph join orders and estimates node domains, relationship cardinalities and extend fan-out. It uses persisted/analyzed statistics including:

- table cardinality;
- distinct counts (HyperLogLog-backed statistics);
- column min/max for range estimates;
- CSR degree distributions/change epochs;
- known primary-key uniqueness.

The cost model accounts for child cost, bound rows, extend output, probe rows, output rows, and an extra build-side penalty. Node-ID hash-join cardinality uses node-domain sizes instead of a generic equality constant.

Accurate graph degree estimates matter as much as expression speed: choosing the wrong first expand can increase intermediate work by orders of magnitude.

## 10. Index and lookup paths

Ladybug has dedicated primary-key scan and query primary-key lookup operators. Persistent primary-key implementations include hash and ART paths; ART also supports ordered/range behavior. The optimizer can turn eligible scans into index access and can remove joins made redundant by identity/uniqueness.

Direct offset arithmetic and row lookup are used after IDs are known. A Java implementation should not route point lookup through a full Arrow scan merely because Arrow is its execution format.

## 11. Predicate, projection, limit and order rewrites

The optimizer pipeline includes:

- boolean folding;
- correlated-subquery unnesting;
- filter pushdown and property predicates;
- grouping-key predicate pushdown before aggregation;
- projection pushdown;
- order-by and limit pushdown;
- `ORDER BY + LIMIT → TopK`;
- unnecessary join/distinct/order removal;
- aggregate-key dependency elimination;
- unwind deduplication;
- foreign join pushdown.

Pushing a predicate into a node/relationship scan saves decompression and materialization. Pushing projection down is especially effective in a property graph, where nodes may have many wide properties but a query touches few of them.

## 12. Specialized graph/query operators

The inspected tree contains rewrites/operators for:

- `COUNT_REL_TABLE` — derive counts/degrees without materializing relationship rows;
- `COUNT_EXTEND_CHAIN` — count fixed-hop walks directly;
- `COUNT_ANTI_EDGE_CHAIN` — specialized anti-edge/count shape;
- `REL_DEGREE_TABLE` — degree counts and top-k degrees;
- `REACHABLE_COUNT` and `GROUPED_REACHABLE_COUNT`;
- packed filtered count;
- adjacency-list intersection;
- recursive extend/path semantics;
- query primary-key lookup;
- top-k instead of full sort.

These avoid producing large intermediate tables. A generic fused SIMD pipeline cannot recover this win after rows have already been enumerated; these transformations belong in logical/physical optimization before code generation.

## 13. Hash join, aggregation and sorting

Hash joins are split into build and probe pipelines. The join table is vector-oriented and keeps temporary arrays sized to the execution vector. Probe can produce up to a vector of matches and integrates SIP.

Aggregations distinguish simple (no grouping) from hash aggregation and use local/global phases. Distinct aggregates use dedicated structures. Order-by uses encoded keys, radix sort, local runs and merge; top-k avoids a full global sort when a limit permits it.

These are blocking boundaries and natural code-generation stage boundaries. Trying to fuse through their mutable shared state would add complexity without eliminating the fundamental materialization.

## 14. MVCC and update locality

Committed persistent chunks remain columnar and immutable enough for efficient scans, while transaction-local inserts and updates are tracked separately. Version information is organized in vector-sized regions; scan selection intersects visibility/deletion state. Checkpoint merges committed changes into new persistent chunks and uses shadow pages for atomicity.

This keeps the read path close to immutable analytics storage while retaining transactions. The cost is extra visibility selection and a second path for local data.

## 15. Memory and allocation optimizations

Observed implementation choices include:

- fixed-capacity vectors and reusable auxiliary buffers;
- one database-owned `ResultSetPool` slot per worker/descriptor, avoiding fresh vectors on repeated prepared execution;
- local operator state per task clone instead of synchronized shared scratch buffers;
- factorized tables for materialization rather than object-per-row tuples;
- direct Arrow result collection paths, including CSR-oriented output, to avoid tuple conversion;
- buffer manager pages, pinning and optimistic page reads;
- free-space reuse delayed until checkpoint safety permits it.

These reduce allocator pressure and improve locality. A JVM port must reproduce the lifetime/reuse behavior with off-heap ownership; relying on GC to reclaim batches is not equivalent.

## 16. Optimization inventory and Java implications

| Mechanism | Primary saving | Preserve in Java as |
|---|---|---|
| CSR adjacency | eliminates generic joins/random reads | native CSR scan kernel and graph-aware planner |
| Dense internal IDs | arithmetic lookup/compact masks | stable `(tableId, offset)` physical type |
| Columnar node properties | reads only referenced values | projected scan and late property fetch |
| 2,048-row vectors | amortizes dispatch, cache locality | configurable `Batch`, not row objects |
| Selection vectors | no filter compaction/copy | selection/active mask as first-class stage value |
| Factorization/multiplicity | avoids repeated bindings | factorized IR and explicit flatten barriers |
| Packed extend | multi-parent adjacency batching | packed child-slice descriptor |
| SIP/Roaring masks | prevents scan I/O | scan-level mask pushdown |
| Compression/zone maps | less I/O and decoding | codec kernels plus metadata predicate checks |
| Morsel scheduling | parallel balance | source-owned atomic/range scheduler |
| Join enumeration/stats | avoids bad intermediates | cost model before codegen |
| Specialized graph rewrites | avoids row enumeration | dedicated logical/physical operators |
| Local/global sinks | scalable blocking operators | pipeline DAG with local sink state |
| ResultSet reuse | avoids allocation churn | query-instance/batch pool tied to allocator scope |

## 17. What code generation can improve

Good initial fusion targets are straight-line fixed-width operations between a scan and a blocking/graph boundary:

- decode/uncompressed load;
- null/selection intersection;
- numeric comparisons and boolean combinations;
- numeric projection/casts;
- hash computation;
- simple aggregate accumulation;
- emitting selected lanes.

Likely non-SIMD islands include regex, general strings, maps/lists, arbitrary UDFs, graph frontier mutation, hash-table mutation, sort, variable-length output allocation, and exception-heavy decimal operations.

A useful generated stage therefore looks like:

```text
storage batch
  → SIMD fixed-width predicate/projection block
  → scalar/opaque island on surviving lanes
  → SIMD fixed-width block on the same buffers/selection
  → sink or graph boundary
```

The boundary should update a selection/validity mask, not convert Arrow to another vector format and back.

## 18. Claims that should not be made without benchmarks

Source inspection supports mechanism claims, not universal speed claims. Benchmark separately:

- warm/cold storage and compressed/uncompressed data;
- sparse/dense selections;
- low/high-degree graph traversals;
- interpreted Ladybug versus Java scalar versus Java Vector API;
- compilation latency and cache-hit rate;
- materialization/factorization costs;
- GC, native memory and peak RSS;
- single-thread and scaling curves.

In particular, query-specific SIMD may improve arithmetic-heavy scans while doing little for adjacency lookup, strings, memory-bound decompression, or a plan dominated by a poor join order.

## 19. Source map

- vectors/selections: `src/common/{vector,data_chunk}`;
- expression dispatch: `src/expression_evaluator`, `src/include/function/*executor*`;
- graph storage: `src/storage/table/{node_table,rel_table,csr_node_group}.cpp`;
- mapper fusion: `src/processor/map/map_extend.cpp`;
- pipeline/tasks: `src/processor/{processor,processor_task}.cpp`;
- optimizer order: `src/optimizer/optimizer.cpp`;
- cardinality/cost: `src/planner/join_order` and `src/storage/stats`;
- SIP: `src/optimizer/acc_hash_join_optimizer.cpp`, `src/processor/operator/semi_masker.cpp`;
- specialized scans: `src/processor/operator/scan`;
- detailed local notes: `docs/morsel_parallelism.md`, `docs/semi_mask_in_scan.md`, `docs/multi_parent_lifetime.md`.
