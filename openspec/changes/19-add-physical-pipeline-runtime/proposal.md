# Proposal

## Why

Ladybug4j must retain Ladybug’s operator mapping, sink-separated pipelines, morsel scheduling, and local/shared state. This is the X100-style execution substrate; generated Java replaces dispatch inside eligible straight-line regions rather than replacing graph/storage/barrier operators.

## What Changes

- Mirror native processor concepts: physical operator, source, sink, mapper, result set descriptor/pool, operator local state, shared state, pipeline/task, dependency, profiler, and query processor.
- Map optimized logical operators to native-shaped physical node scan, index lookup, packed extend, filter/projection stage, flatten, limit, semi-mask, intersection, aggregate, distinct, top-k, existence, and result collector contracts. ID-keyed `HashJoin` build/probe and semi-mask production are executed by stage 20; until then a plan containing them fails at mapping with the stable unsupported-feature diagnostic.
- Build every operator on the stage-15 validated batch views, selection writer, and primitive ID access, and on stage-16 page access. Operators allocate no Java object per row and no native buffer per steady-state batch; the stage-15 allocation-budget tests extend to each operator.
- Model generated-block, physical-operator, and pipeline/task boundaries separately. CSR expansion always ends a straight-line generated block and remains a visible physical operator, but cuts a pipeline only when its variable-cardinality cursor/state is exposed as a source or sink. Cut pipeline/tasks at sources, required CSR source transitions, mutable/blocking sinks, exchanges, and result ownership transfer. Keep generated expression regions as replaceable physical stage nodes.
- Implement coarse source-owned morsels: node groups/ranges, bound-node CSR ranges, index ranges where safe, and materialized sink ranges. Workers process many vectors before acquiring another morsel.
- Clone operator/local state per worker, share immutable/global state, and require local combine followed by finalize before dependent pipelines start.
- Reuse `ResultSet`/vectors through bounded per-worker pools. Preserve selections, multiplicity, factorization, and packed child slices across streaming operators.
- Implement cancellation and first-error propagation: cancel siblings, join tasks, close local/sink state, release pins/leases, and transfer no partial result.
- Implement read-only snapshot contract over clean committed files. MVCC write transaction, local storage, undo, commit, and rollback contracts remain placeholders.
- Collect wall/CPU time, morsels, vectors, rows, selected rows, expansions, flattened rows, bytes read/decompressed/copied, index mode, SIMD/scalar rows, memory high-water, and cancellation checks.
- Test exact-once morsel coverage, dependency order, local combine/finalize, multi-worker equivalence, high-degree CSR continuation, failure/cancellation cleanup, deterministic ordered results, and lease/pin balance.

Acceptance requires all benchmark plan fragments without hash joins to run through mapped physical pipelines with scalar evaluators and produce reference-equivalent results before code generation is enabled.

## Capabilities

### New Capabilities
- `processor/pipeline-runtime`: Native-shaped physical mapping, sink-separated pipelines, morsel scheduling, local/shared state, result reuse, cancellation, and profiling.

### Modified Capabilities
None.

## Impact

Implements the common execution architecture shared by scalar and generated paths and preserves the deliberate divergence point from native evaluator dispatch.
