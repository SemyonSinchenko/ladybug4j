# Kernel Library and Code Templates

**Status:** early design draft  
**Role:** trusted semantic building blocks used by scalar execution and generated stages

## 1. Goals

The kernel layer shall:

- define one semantic contract for interpreted, scalar-generated and Vector API paths;
- operate on validated Arrow-compatible buffers through `MemorySegment`/typed views;
- avoid `FieldVector` dispatch in inner loops;
- handle validity, selection, tails, overflow and cancellation explicitly;
- expose metadata so the codegen analyzer can partition stages;
- keep generated source small and auditable.

A kernel is not necessarily a Java method call. Small kernels can be template-inlined; complex kernels can call precompiled helpers.

## 2. Kernel descriptor

```java
record KernelDescriptor(
    KernelId id,
    PhysicalType[] inputs,
    PhysicalType output,
    NullRule nullRule,
    ErrorRule errorRule,
    EnumSet<Capability> capabilities,
    Effect effect,
    CostModel cost,
    TemplateId scalarTemplate,
    TemplateId vectorTemplate,
    int abiVersion) {}
```

Registry lookup uses resolved physical types and semantic options. There is no runtime string lookup in generated loops.

## 3. Kernel families

### Fixed-width elementwise

- arithmetic: add/subtract/multiply/divide/modulo/negate/abs;
- comparisons and null-safe comparisons;
- numeric/temporal casts;
- boolean truth tables;
- date/timestamp arithmetic where fixed-width semantics permit;
- hash mixing;
- conditional/select (`CASE`) with mask control.

### Selection and validity

- bitmap AND/OR/AND-NOT;
- Arrow validity load/store;
- bitmap ↔ indexed selection conversion;
- selected count/popcount;
- null discard;
- stable compaction/gather/scatter.

### Reductions

- count, count-valid, sum, min/max;
- local aggregate state update;
- hash/group key preparation.

### Storage decode

- uncompressed copy/view;
- boolean/integer bit-pack decode;
- constant expansion/view;
- ALP decode plus exceptions;
- native Ladybug null-mask inversion;
- zone-map predicate checks.

### Graph

- CSR offset/length lookup;
- contiguous neighbor/property scan;
- packed parent child-prefix construction;
- neighbor semi-mask application;
- sorted adjacency intersection;
- degree/count helpers.

### Variable-width/nested islands

- UTF-8/string comparison, contains, regex;
- offset-length computations;
- list/struct/map access;
- two-pass builders;
- UDF adapter.

## 4. Stable generated-stage helpers

Generated classes import only public, versioned helper APIs such as:

```java
final class KernelRuntime {
    static final VectorSpecies<Long> LONG_SPECIES = LongVector.SPECIES_PREFERRED;
    static void checkCancelled(StageContext context, int row) { ... }
    static long validityWord(MemorySegment validity, long bitOffset) { ... }
    static void storeValidityWord(MemorySegment validity, long bitOffset, long word) { ... }
}
```

Do not generate calls into Arrow internals. Arrow adaptation occurs before/after the stage.

## 5. Template: dense nullable long comparison

Illustrative generated structure (exact Vector API calls depend on the pinned JDK):

```java
var species = KernelRuntime.LONG_SPECIES;
int lanes = species.length();
int i = 0;
for (; i + lanes <= rowCount; i += lanes) {
    VectorMask<Long> active = selection.longLaneMask(i, species)
        .and(validity.longLaneMask(leftValidity, i, species))
        .and(validity.longLaneMask(rightValidity, i, species));

    LongVector l = LongVector.fromMemorySegment(species, leftData,
        ((long) i) << 3, ByteOrder.LITTLE_ENDIAN, active);
    LongVector r = LongVector.fromMemorySegment(species, rightData,
        ((long) i) << 3, ByteOrder.LITTLE_ENDIAN, active);
    VectorMask<Long> pass = l.compare(VectorOperators.GE, r).and(active);
    selection.andLanes(i, pass);
}
scalarTail(i, rowCount, ...);
```

The real template must account for a batch slice base offset and must use the JDK's exact overloads. Masked loads never justify an out-of-bounds address; full-vector loop bounds or an in-range tail mask are mandatory.

## 6. Template: fused predicate and projection

```java
for each vector block {
    active = inputSelection & valid(age);
    ageV = load(age, active);
    pass = (ageV >= min).and(active);
    doubled = ageV.mul(2);
    store(output, doubled, pass);
    writeOutputValidity(pass);
    refineSelection(pass);
}
```

Because predicate and projection share `ageV`, fusion removes a second load and a second selected-position loop. If checked multiplication is required, insert an overflow precheck and scalar exceptional-lane path; plain wrapping multiplication is legal only when query semantics specify it.

## 7. Template: sparse scalar fallback

```java
int out = 0;
for (int k = 0; k < selection.size(); k++) {
    int i = selection.position(k);
    if (!validity.isValid(inputValidity, i)) continue;
    long v = input.get(ValueLayout.JAVA_LONG_UNALIGNED, base + ((long) i << 3));
    if (v >= min) {
        output.set(..., ((long) i << 3), checkedMultiply(v, 2));
        validity.setValid(outputValidity, i);
        selection.setPosition(out++, i);
    }
}
selection.setSize(out);
```

For very sparse input this avoids loading mostly inactive vector lanes and avoids compaction copies.

## 8. Null kernels

Validity must be composable without decoding it to `boolean[]`. Provide word-at-a-time helpers and lane masks.

For strict binary operator:

```text
outValid = active & leftValid & rightValid
```

For filter:

```text
newActive = active & predicateValid & predicateTrue
```

For Arrow validity buffer absence, treat every logical row as valid. For result buffers, omit validity only if analysis proves no null output and the Arrow adapter supports that representation.

Three-valued boolean kernels should operate on `(trueBits, validBits)` pairs. For example, formulas for AND/OR are centralized and shared by scalar/vector tests rather than hand-written by each generated stage.

## 9. Checked arithmetic

Java integer vector arithmetic wraps. If Cypher semantics require overflow errors, templates shall not silently use it.

Possible checked add strategy:

```text
sum = a + b
overflow = ((a ^ sum) & (b ^ sum)) < 0
if overflow mask non-empty:
    find first exceptional logical lane in evaluation order
    run/throw scalar semantic error
store sum for non-exceptional lanes
```

Division identifies zero divisors and signed min/-1 overflow where applicable. Floating-point kernels preserve Java/IEEE raw behavior required by the scalar oracle, including NaN and signed zero comparisons.

## 10. Cast kernels

Each cast descriptor declares:

- rounding/truncation;
- overflow behavior;
- accepted text syntax;
- time zone/context dependency;
- null behavior.

Vectorize only value-preserving/well-specified fixed-width casts. String parsing, decimal rescaling with arbitrary precision and time-zone conversion are scalar islands until dedicated vector algorithms exist.

## 11. Decode kernels

Native Ladybug pages are not Arrow buffers. A scan kernel combines decoding with predicate/projection where possible:

```text
zone-map check
  → skip segment OR
load compressed block
  → decode only needed values/ranges
  → invert native null bits to Arrow validity
  → apply pushed predicate
  → write projected Arrow-compatible buffers
```

Avoid decoding an entire node group into an intermediate Arrow table. Decode one execution batch and fuse simple pushed expressions into the decode loop where codec semantics allow it.

Constant encoding should produce a constant column view or broadcast vector; do not materialize N identical values unless a consumer requires plain storage.

## 12. Graph kernels

CSR expand is an operator boundary because one parent yields variable children, but its inner data path is specialized:

```java
for each active parent {
    long begin = offsets[parent];
    long len = lengths[parent];
    copy/decode neighbor[begin .. begin+len) into output batches;
    append child-prefix offset for packed parent mapping;
}
```

Optimizations:

- process multiple parents per output batch;
- preserve contiguous adjacency slices;
- read only requested relationship columns;
- test neighbor semi-mask before property decode when possible;
- use sorted-list intersection kernels for multi-edge patterns;
- count from lengths/visibility when rows need not be emitted.

The Vector API may accelerate neighbor mask tests/intersections, but preserving CSR order and avoiding materialization are the primary wins.

## 13. Hash and aggregate kernels

Hash calculation over fixed-width keys can be vectorized, while table mutation/probing remains a specialized helper with local state. Generated code may fuse:

```text
expression → null/key normalization → hash → helper.probe/build
```

Simple aggregate reduction can use vector reductions into worker-local state. Grouped aggregation computes keys/hashes in a SIMD block then calls a batch hash-table update helper. Avoid a virtual helper call per row; helper APIs accept vectors/selection ranges.

## 14. Variable-width island contract

```java
interface IslandKernel {
    void evaluate(IslandInput input, MutableColumnView[] outputs,
                  Selection selection, StageContext context);
}
```

An island:

- receives borrowed views;
- iterates only active lanes unless declared batch-wide;
- refines selection and writes output validity;
- allocates only through supplied scratch/output allocators;
- retains nothing after return;
- declares whether it preserves order/cardinality.

A regex island receives a precompiled regex object in constants; user patterns are not embedded in generated Java source.

## 15. Template generation rules

- Templates are code-owned resources, not user strings.
- Generated local names use numeric IR IDs.
- Every offset uses checked long arithmetic before narrowing.
- Method/source size budgets split oversized stages.
- Repeated expressions are emitted once according to liveness.
- Constant values are loaded from `StageConstants` unless safe primitive literals.
- Cancellation checks occur at configurable block intervals and before long islands.
- Profiling counters are block-level, never per-lane atomics.

## 16. Scalar oracle

Every descriptor has a scalar semantic implementation independent enough to catch generator errors. It is used for:

- unsupported hardware/JDK;
- sparse selections/tails;
- differential tests;
- debug sampled verification;
- interpreted warmup while compilation is pending.

The oracle must not simply call the generated Vector API template one lane at a time.

## 17. Benchmark matrix

For each kernel family benchmark:

- type and operation;
- batch sizes 256–16,384;
- selection densities 100%, 50%, 10%, 1%, clustered and random;
- null densities 0%, 1%, 50%, 100%;
- aligned and sliced/misaligned buffers;
- constant, plain and compressed inputs;
- scalar, generic vector helper and fused generated stage;
- allocation and bytes copied as well as ns/row.

Kernel admission requires semantic tests first and a demonstrated win in at least the intended density/shape region.

## 18. Versioning

Kernel descriptors/templates have an ABI version included in code-cache keys. A semantic change (overflow, null behavior, collation), helper signature change, or generated layout change increments it. Old generated classes are never loaded against an incompatible runtime.
