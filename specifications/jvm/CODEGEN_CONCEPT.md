# Query-Specific Code Generation Concept

**Status:** early design draft  
**Compiler:** Janino first, replaceable through `StageCompiler`  
**Execution target:** scalar Java plus Vector API on Arrow-compatible `MemorySegment` buffers

## 1. Principle

Do **not** generate Vector API calls directly from the parsed query AST. The AST does not yet know resolved overloads, physical types, nullability, storage path, factorization, selection density or blocking boundaries.

The flow is:

```text
AST
 → bound typed expressions
 → optimized logical plan
 → graph-aware physical pipeline plan
 → typed StageIR
 → capability/effect analysis
 → SIMD block / non-SIMD island partitioning
 → generated Java source
 → Janino class
```

Code generation is a backend transformation after graph and relational optimization.

## 2. Stage boundaries

A stage is the largest useful straight-line region within one pipeline, bounded by operations such as:

- source/morsel acquisition;
- CSR adjacency expansion and packed parent/child mapping;
- hash-table build/probe with variable match count;
- aggregate/sort/distinct materialization;
- exchange between workers;
- variable-length allocation requiring a sizing pass;
- transaction/write side effects;
- result ownership transfer.

A boundary does not necessarily mean an Arrow conversion. Neighboring stages can consume the same `Batch`/buffers through selection and column views.

## 3. StageIR

A minimal SSA-like IR:

```text
Stage
  input schema, output schema, row domain
  selection representation
  values:
    ColumnRef(type, nullable, encoding)
    Constant(type, value)
    Expr(op, inputs, type, nullRule, errorRule, effects)
  actions:
    RefineSelection(predicate)
    WriteColumn(value, target)
    ScalarIsland(inputs, outputs, lanePolicy)
    SinkAction(...)
```

Each value carries:

- logical and physical type;
- nullability and validity source;
- fixed/variable width;
- encoding (plain, constant, dictionary, compressed input, nested);
- row domain/factorization group;
- determinism and side effects;
- exception behavior;
- whether evaluation order is observable.

## 4. Capability lattice

Each expression/operator is classified, not simply marked vectorizable/non-vectorizable.

```text
VECTOR_DENSE       contiguous lanes, direct vector kernel
VECTOR_MASKED      vector kernel supports validity/selection masks
VECTOR_GATHER      legal gather/scatter; use only if cost model approves
SCALAR_LANE        scalar loop over active lanes, no batch materialization
SCALAR_BATCH       opaque function consumes/produces vectors
BARRIER            changes cardinality/ordering/factorization or owns state
SIDE_EFFECT        ordered scalar execution required
UNSUPPORTED        interpreted fallback or planning error
```

Capabilities are determined by `(operation, physical types, null rules, encoding, JDK species, selection shape)`, not operation name alone.

Examples:

| Operation | Typical class |
|---|---|
| int/long/float arithmetic | `VECTOR_MASKED` |
| fixed-width comparisons | `VECTOR_MASKED` |
| boolean combination | often vector bitmask operations |
| widening numeric cast | vector where Vector API conversion is supported |
| checked narrowing/overflow | vector precheck plus scalar/error handling, or scalar |
| string length on Arrow offsets | vectorizable offsets arithmetic; null masked |
| regex/collation | `SCALAR_LANE` or `SCALAR_BATCH` |
| list/map transform | scalar/variable-width island |
| arbitrary UDF | scalar batch/lane according to declared ABI |
| CSR expand | `BARRIER`, internally may use vector kernels |
| hash table mutation | `BARRIER`/specialized operator |
| COUNT/SUM | vector reduction or sink-local state |

## 5. SIMD blocks and non-SIMD islands

The intended shape is:

```text
input batch
  → SIMD block A
  → non-SIMD island B
  → SIMD block C
  → sink
```

All three use the same batch buffers. A block transition passes:

- row count;
- selection/active mask;
- validity masks;
- produced column buffers or scalar scratch columns.

No Arrow vector is exported/imported at B. A scalar lane island loops only active rows, writes its output column and validity, then C resumes.

### 5.1 Partition algorithm

1. Topologically order expressions while preserving side effects and short-circuit semantics.
2. Identify common subexpressions and liveness.
3. Propagate capabilities from leaves upward.
4. Build maximal vector regions subject to a source-size/bytecode budget.
5. Keep cheap scalar nodes inside a vector loop only if scalar extraction does not serialize every lane or inhibit the surrounding vector work.
6. Otherwise close the vector block, execute an island over surviving lanes, then open a new block.
7. Insert materialization only for live values crossing boundaries.
8. Estimate dense/masked/gather/scalar costs and choose the lowest-cost legal shape.

“Maximal fusion” is not always optimal. Very large generated methods increase Janino/JVM compile time and can prevent C2 optimization.

## 6. Selection-aware planning

SIMD efficiency depends on active density.

- Dense contiguous input: direct loads/stores.
- Dense bit mask: masked vector operations.
- Moderately sparse: optional compact-to-scratch or gather.
- Very sparse: scalar loop over indexed positions.

The stage has a prepare-time estimate and may include a low-cost runtime branch:

```java
if (selection.isDenseEnough(DENSE_THRESHOLD)) {
    runVectorPath(...);
} else {
    runScalarSelectedPath(...);
}
```

Do not generate a unique class for observed row counts/densities; that would explode cache cardinality.

## 7. Null semantics

Every operator descriptor supplies a null rule:

- `STRICT`: null if any required input is null;
- `NULL_SAFE`: e.g. `IS NULL`, `IS DISTINCT FROM`;
- `THREE_VALUED_BOOLEAN`;
- `CUSTOM`.

For a strict vector expression:

```text
valid = active ∧ valid(left) ∧ valid(right)
result = op(left, right) under valid mask
```

A filter retains only lanes where predicate is valid and true. Null is not true. Generated code must zero/define output validity for all logical rows it publishes, including tails.

Boolean `AND`/`OR` require three-valued truth tables and query-language short-circuit rules. If a child can throw or has side effects, eager vector evaluation is illegal even when bitwise truth results would match.

## 8. Error and side-effect semantics

IR nodes declare:

- may throw (division by zero, overflow, invalid cast);
- deterministic/stable/volatile;
- reads context;
- writes state;
- ordered side effect.

Strategies:

- vector precompute exceptional-lane mask; if non-empty, process in scalar query order to throw the correct first error;
- use widened vectors then range-check narrowing casts;
- keep volatile functions and sequence operations in ordered islands;
- never evaluate a branch that language short-circuiting says is unreachable when it can throw or mutate.

Generated and scalar reference paths must report equivalent error classes and source expression locations.

## 9. Generated class ABI

Generated classes implement a stable small interface and contain no query values in source text.

```java
public final class Stage_ab12cd implements CompiledStage {
    private final StageConstants c;
    public Stage_ab12cd(StageConstants c) { this.c = c; }

    @Override
    public int run(Batch input, Batch output, StageContext ctx) {
        // template-expanded loops only
    }
}
```

Constants, regular expressions, collators, UDF handles and catalog objects live in `StageConstants`. Generated code refers to integer slots. This avoids source injection and permits normalized cache reuse.

## 10. Janino integration

`StageCompiler` accepts canonical StageIR and returns a `CompiledStageFactory`.

Compile pipeline:

1. validate IR and source budget;
2. canonicalize names/constant slots;
3. calculate cache key;
4. render from trusted templates;
5. compile with a restricted parent class loader;
6. instantiate and run verification input if configured;
7. publish atomically to cache.

Janino must see the Vector API module/classes under the selected JDK launch configuration. CI must run with exactly the production `--add-modules`/module path. If Janino cannot support a required bytecode/JDK feature, the backend may call precompiled vector kernel helpers or switch to javac/bytecode generation without changing StageIR.

## 11. Cache key and invalidation

Include:

- canonical StageIR hash;
- physical input/output schemas and nullability;
- kernel template ABI version;
- JDK feature version and Vector API module version;
- preferred species/CPU feature policy;
- overflow/cast/collation/time-zone semantics;
- selection representation policy;
- relevant function/UDF implementation versions;
- generated debug/profiling mode.

Do not include parameter values unless they change generated control flow. Catalog statistics affect plan choice and therefore StageIR, while data changes generally do not invalidate a pure stage.

Use bounded caches. Cache factories/classes, never query buffer references. A cache entry must have a reclaimable class loader or a deliberate bounded shared loader strategy.

## 12. Compilation policy

Three modes:

- **eager prepared:** compile during prepare for repeatedly executed statements;
- **tiered:** begin with scalar/interpreted StageIR, compile after invocation/row threshold;
- **precompiled fallback:** use generic vector kernels when source compilation is unavailable.

Record compile queue time, render time, Janino time, generated source/bytecode size, execution count and deoptimization/fallback reason. A one-shot query should not spend 50 ms compiling a stage that saves 1 ms.

## 13. Interaction with graph/factorized execution

- Packed CSR output carries parent slice offsets as batch metadata.
- A SIMD block over child properties keeps that mapping intact.
- Expressions on parent values may be evaluated once per parent and referenced factorized, not expanded per child.
- `Flatten` is an explicit IR barrier with an estimated expansion cost.
- Semi masks are pushed into scans/extends; codegen consumes the resulting selection but does not replace mask pushdown with a late filter.
- Specialized count/degree/reachability operators are selected before StageIR and may expose internal vectorized subkernels separately.

## 14. Example lowering

Query fragment:

```cypher
MATCH (p:Person)
WHERE p.age >= $min AND regex(p.name, $pattern)
RETURN p.age * 2 AS doubled
```

Possible lowering:

```text
scan projected columns age,name
SIMD A:
  active0 = scan selection & valid(age)
  active1 = active0 & (age >= parameter[min])
ISLAND B:
  for lane in active1:
      regexResult[lane] = regex(name[lane], compiledPattern)
  active2 = active1 & regexResult
SIMD C:
  doubled = age * 2 under active2
emit doubled, validity=active2
```

`age` is not copied between regions; B reads the name offsets/data and refines the same selection.

## 15. Explainability

`EXPLAIN CODEGEN` should show:

```text
Stage 3 [Scan(Person) → Result]
  rows: estimate 2.1M, batch 2048
  selection: BITMASK, estimated density 0.14
  SIMD block 0: age >= $0 (LongVector, preferred species)
  scalar island 1: regex(name,$1), lanes=selected
  SIMD block 2: age * 2
  buffers materialized: regexResult bitmap, doubled:int64
  barriers: none
  fallback: scalar path for indexed density < 3%
  cache: key ..., HIT
```

This is required for debugging performance and semantic partitioning.

## 16. Verification

For every generated stage:

- randomized differential tests against scalar StageIR;
- all-null/no-null/random-null inputs;
- empty, tail-only and full batches;
- dense and adversarial sparse selections;
- min/max values, overflow, NaN, infinities and signed zero;
- sliced/misaligned buffers;
- deterministic error-lane ordering;
- cancellation and buffer-close behavior.

A debug mode can sample batches, execute scalar and generated paths into separate scratch outputs, and compare values, validity, selection and exceptions before allowing wider deployment.

## 17. Non-goals of code generation

The first generator will not emit bespoke parser, WAL, storage codec, hash-table or graph-search classes per query. Those should begin as well-tuned reusable operators/kernels. Generate only where eliminating expression dispatch/intermediate passes has a clear payoff.
