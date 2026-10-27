# Ladybug4j Agent Guide

## Purpose and current state

Ladybug4j is a research prototype for a read-only Java reimplementation of selected Ladybug behavior, plus an experiment in query-specific Vector API code generation. It is not a production database yet.

As of 2026-10-27, OpenSpec stages 01–20 are implemented and archived: baseline/tooling, native-shaped contracts, F0 format read, W0 WAL inspection, the vector memory model, catalog, node columns, byte-string kernels, CSR relationships, indexes, Cypher parser, binder/functions, the logical planner, plan representation for optimization, vector-memory hot paths, native read paths, the graph-aware optimizer, the scalar expression engine, the physical pipeline runtime, and ID-keyed hash join with semi masks. Read-only queries built from streaming operators (node scans, primary-key lookups, CSR extends, filters, projections, flatten, skip/limit, flat-column accumulate), inner hash joins on node internal IDs, and node-key semi masks execute end to end through the `main` `Database`/`Connection` API with morsel-driven workers; hash joins on other keys or of other join types, intersect, aggregates, distinct, order-by, unflat accumulates, and the other deferred operators fail at mapping with stable diagnostics. Stage 21 (generated SIMD stages) is implemented and pending archive: every expression-stage region (adjacent filters and projections) is lowered after mapping to typed stage IR, classified, partitioned into Vector API blocks and scalar islands, rendered from trusted templates, compiled with Janino through a bounded per-database cache, and bound per execution in interpreted, eager (default), or tiered mode, with the scalar evaluators as oracle and complete fallback, a verification mode, and `PreparedStatement.explainCodegen()`. Every benchmark-fragment region that evaluates an expression runs generated, and pass-through projections report `EMPTY` and keep their operators; only local smoke measurements exist. Stages 22–24 are ordered proposals under `openspec/changes/` and must not have implementation code yet. Stages 14–16 and 20 were inserted after a design review: plan representation for optimization, vector-memory hot paths, native read paths, and ID-keyed hash join with SIP. The former stages 14–20 were renumbered; `openspec/README.md` maps the old numbers used in archived documents to the current ones. Check `support-matrix.json` for the exact compatibility claims, and verify current progress against `openspec/changes/archive/` rather than this guide before assuming what exists.

Optimize for:

1. semantic correctness;
2. explicit native-memory lifetime;
3. native graph/storage behavior;
4. human-readable code;
5. measured performance.

Do not add production ceremony that the prototype does not need. In particular, do not add migration frameworks, rolling-upgrade support, compatibility shims, deprecated aliases, abstract extension systems, or complicated backward-compatibility paths unless the user explicitly requests them. Internal Ladybug4j APIs may change during the prototype; update callers and tests in the same change.

This does **not** relax native-format correctness. Compatibility with the pinned Ladybug source is an explicit, fixture-tested contract and must never be approximated.

## Sources of truth

Read these before implementing a stage:

1. `openspec/README.md` — normative architecture, target, capability levels, and stage order.
2. The relevant `openspec/changes/<stage>/proposal.md`.
3. Accepted earlier proposals on which that stage depends.
4. Ladybug tag `v0.21.1` source and generated golden fixtures for native behavior.
5. `specifications/jvm/` for architectural rationale and detailed concepts.

`specifications/LADYBUG_WAL_SPECIFICATION.md` and `specifications/LADYBUG_KNOWN_OPTIMIZATIONS.md` describe a newer Ladybug commit. They are research references, not implementation truth for `v0.21.1`.

If prose, pinned source, and fixtures disagree, stop and investigate. Do not guess a layout or silently choose the convenient interpretation. Record the resolution in the relevant specification or fixture manifest.

Implement stages in OpenSpec order. A stage may use only behavior accepted in earlier stages. Do not solve a dependency by quietly implementing a large part of a later stage.

## Repository boundaries

- Root project code follows the native-shaped Gradle subprojects and packages listed in `openspec/README.md`.
- `ladybug/` is the upstream source/oracle checkout. Do not modify it as part of Ladybug4j implementation unless the task explicitly asks for an upstream patch or fixture-only instrumentation. Its nested `AGENTS.md` applies inside that directory.
- The Java build must not require the `ladybug/` checkout at runtime.
- Generated ANTLR sources, generated fixtures, and generated benchmark artifacts must be reproducible. Do not hand-edit generated output.
- Preserve upstream license notices and provenance for copied grammar, source fragments, workloads, and fixtures.

## Java style: simple and readable

Prefer straightforward Java over framework-shaped or “enterprise” Java.

- Use small concrete classes, records for immutable data, enums for stable finite values, and ordinary methods.
- Introduce an interface only for a real boundary: multiple implementations, an ownership boundary, a backend contract, or a useful test seam.
- Prefer explicit control flow and data flow over reflection, annotations with hidden behavior, service locators, dependency-injection containers, or runtime classpath discovery.
- Avoid an interface/abstract base/factory/builder/implementation stack for one concrete type.
- Avoid deep inheritance, visitor hierarchies where a clear switch is enough, generic repository layers, DTO-to-DTO mapping chains, and speculative plugin APIs.
- Do not mechanically translate C++ header/source separation, templates, pointer wrappers, or class hierarchy into Java.
- Preserve recognizable Ladybug terminology and responsibilities, but model them idiomatically.
- Keep state ownership visible in fields and constructors. Avoid mutable global state and hidden singletons.
- Keep public APIs narrow. Default to package-private for implementation details.
- Use descriptive names. Avoid abbreviations except established domain terms such as CSR, WAL, SIMD, IR, ID, and MVCC.
- Prefer readable primitive loops in hot paths. Do not use streams, boxing, collectors, or per-row lambdas in scan/kernel loops.
- Do not add a dependency when the JDK or a small local implementation is sufficient.
- Do not use dynamic dependency versions. Follow the pinned versions and lockfiles.
- Avoid speculative configurability. Add a setting only when the roadmap, semantics, or a measured experiment needs it.
- Keep changes focused. Do not reformat or redesign unrelated code.

Mirror responsibilities, not boilerplate. A support registry plus one meaningful placeholder boundary is usually better than dozens of empty classes created only to resemble a C++ directory tree.

## Comments and documentation

Code should be understandable from its names, types, and structure.

- Comments explain non-obvious invariants, binary-layout facts, ownership constraints, semantic traps, or the reason for an unusual optimization.
- Do not put chain-of-thought, implementation diary entries, ticket narration, prompts, or model notes in code comments.
- Do not paste large sections of specifications into source files.
- Do not add verbose comments that merely restate each line.
- Add Javadoc to public contracts when callers need information that signatures cannot express, especially ownership, lifetime, null/error semantics, or support limits.
- Keep source provenance, long design explanations, and fixture-generation details in manifests or documentation, not repeated throughout implementation classes.
- Use TODOs only when they identify a concrete missing capability or tracked follow-up. Unsupported functionality should normally use the project's support metadata and deterministic exception instead.

## Architecture invariants

- Keep the flow: parser → binder → logical planner → optimizer → physical mapper → pipeline DAG → scalar or generated stage.
- Code generation is an execution backend. It must not replace binding, graph planning, CSR, indexes, storage decoding, or blocking operators.
- Graph-native CSR, dense IDs, selection vectors, multiplicity, packed expansion, factorization, SIP, and specialized count/existence operators remain first-class.
- Do not flatten factorized data or compact a selection merely to simplify an implementation. Such materialization must be explicit, justified by the consumer/cost model, and measured.
- Distinguish generated-block boundaries, physical-operator boundaries, and pipeline/task boundaries.
- Use one runtime hierarchy:
  - `ValueVector` supplies the column/buffer-view role;
  - `DataChunk` is one batch and row/factorization domain;
  - `ResultSet` groups chunks, multiplicities, and factorization domains;
  - `CompiledStage` borrows those views directly.
- Do not introduce a second owning `Batch`/column hierarchy.
- Scalar execution is the semantic oracle and complete fallback. Implement and test scalar semantics before or with a generated/vector path.
- Generated and scalar paths must agree on values, validity, selection, errors, and error order.

## Memory and ownership contract

These rules are mandatory, including in prototype code.

### Physical buffers

- Execution uses one Arrow-compatible physical layout for data, offsets, and validity. Do not copy into a private SIMD layout and back at stage boundaries.
- Arrow wrappers are adapters around the same bytes, not the inner-loop API.
- Fixed-width hot paths allocate no object per row.
- Do not allocate a `FieldVector` inside each expression/operator.
- Use little-endian access explicitly where required. Validate alignment but support unaligned/sliced buffers.
- Internal IDs are logically `(tableId, offset)`, decode native AoS bytes as `(offset, tableId)`, and normally use named table-ID and offset struct-of-arrays buffers during execution.

### Owners and leases

- Every native buffer has exactly one owner and zero or more retained leases.
- A lease is the authority to access its bounded `MemorySegment`. A segment must never outlive its lease.
- `MemoryOwner.close()` is idempotent: it rejects new leases, releases the owner's root reference, and defers physical release until the last retained lease closes.
- Scope closure must report outstanding non-result leases as leaks.
- A batch/chunk closes its leases exactly once.
- Generated stages borrow input/output buffers. They do not close, retain indefinitely, or own them.
- A task must retain every buffer before publishing work to another thread.
- A client result owns independently retained leases and remains valid after query-scope cleanup until `QueryResult.close()`.
- Cleaner support may log leaked client results, but cleaners/finalizers are never the normal release path.

### Arrow, FFM, and mapped storage

- Arrow-owned memory is the initial execution mode. Arrow reference counts remain authoritative.
- Create bounded FFM views only through the sanctioned adapter established by the feasibility spike.
- Do not use unbounded raw-address segments, internal Netty APIs, or direct `ArrowBuf.memoryAddress()` calls from kernels.
- Never make Arrow and an Arena both believe they own and may free the same address.
- Mapped pages are read-only borrowed storage. Writable results must not alias compressed/native pages.
- A zero-copy mapped view is allowed only when layout, byte order, alignment, validity, lifetime, and snapshot safety are all proven.
- Do not store a `MemorySegment`, `ArrowBuf`, lease, storage object, or raw address in generated classes or global caches.

### Validity, selection, and bounds

- Internal validity uses Arrow polarity: bit `1` means valid. Invert Ladybug null masks once during decode.
- Zero unused validity tail bits before exposing results.
- Preserve `ALL`, ordered `INDEXED`, and `BITMASK` selections. Selection positions are ordered and unique unless a specific operator contract says otherwise.
- No hidden compaction. Count and report copies by reason.
- Check every length, offset, page range, prefix sum, and multiplication/addition for overflow before allocation or access.
- Validate variable-width offsets as monotonic and within the data buffer.
- Vector loops require full-vector bounds or safe in-range tail masks. A masked load is not permission to form an out-of-bounds address.

### Reuse, concurrency, and cleanup

- Reuse bounded per-worker/per-pipeline buffers and metadata shells. Grow geometrically under the memory governor; do not allocate per batch when reuse is possible.
- One worker writes an output region at a time unless ranges are explicitly partitioned.
- Cross-thread publication must establish a happens-before edge through scheduler state/queues.
- On failure or cancellation, cancel siblings, join tasks, close untransferred leases and pins, discard local sink state, and return no accidentally owned partial result.
- Track native bytes, high-water marks, allocations, retains/releases, page pins, wrappers/views, compactions, and copied bytes.

## Hot paths: object graph, GC pressure, and allocation

These rules apply to all new code and to every change that touches existing code on a hot path. Some existing code violates them; stages 15–16 track those cases. Do not copy patterns from that code.

A hot path is any loop that runs per row, value, edge, page, or steady-state batch: storage decode, CSR expansion, index probes, selection handling, expression kernels, generated stages, operators, and sink updates. Planner and optimizer enumeration loops are plan-time hot paths.

### Allocation budget

- **Per row/value/edge:** no Java objects of any kind. That excludes records such as `InternalId`, boxed primitives, `Optional`, iterators, lambdas or captured closures, varargs arrays, `String`, and exceptions used for control flow.
- **Per steady-state batch:** no native allocation, no `Arena` creation or close, no governor or scope registration, and no new heap array. A borrowed batch may allocate only a small documented constant of shell objects.
- **Per morsel:** a bounded number of small objects is acceptable.
- **Per query/prepare:** setup allocation is fine but must be bounded by plan size, not data size.
- **Steady-state reuse:** reuse page buffers, scratch arrays, selection buffers, and output vectors across batches. Do not allocate a `byte[]` per page read or a heap array per batch. Avoid per-batch arrays large enough to become G1 humongous objects.
- **Selections:** refine selections in place in reusable scratch. Do not build a new selection from a heap array per batch.

### Object graph shape

- The number of live heap objects must scale with plan size and worker count, never with rows, edges, pages, or distinct keys. GC marking cost then stays independent of data volume.
- Large or long-lived data structures use off-heap or primitive-array SoA layouts, accounted by the memory governor. This covers hash tables, rebuilt indexes, dictionaries, adjacency, aggregate/distinct state, and result buffers. Do not use `HashMap<Long, …>`, `List<InternalId>`, per-entry node objects, or collections of boxed keys for data-sized state.
- Records and small immutable objects are right for plans, catalog entries, metadata, and diagnostics. They are wrong for values.
- Structural `equals`/`hashCode` on large record trees is O(tree size). Cache hash codes and unique names, and use operator IDs or identity rather than repeated structural comparison in enumeration loops.
- Execution data stays as bytes, offsets, and primitive buffers. Create `java.lang.String` only at API, TUI, and diagnostic boundaries.

### Loop shape the JIT can optimize

- Validate once per batch, then loop raw. Check lease/generation state, bounds, offsets, and overflow at the batch or view boundary. Inner loops then use final local copies of segments, primitive `int` indices, and counted loops so C2 can hoist loads, eliminate range checks, and vectorize.
- Keep these out of inner loops:
  - `synchronized`, locks, atomics, `LongAdder`, and volatile reads or writes;
  - governor, scope, or lease calls;
  - filesystem calls such as `Files.exists`;
  - logging and string building;
  - `Math.*Exact` on values already proven in range;
  - per-value interface dispatch.
- Do a dispatch per page or per batch, not per value. Keep call sites monomorphic: for example, do not mix heap and native `MemorySegment` implementations at one kernel call site.
- Build exception messages only on the failure path. A diagnostic must not cost anything when no error occurs.
- Prefer word-at-a-time bit manipulation and bulk little-endian loads over byte-by-byte assembly or per-value division and modulo.
- Counters and profiling state are worker-local primitives, merged at morsel or pipeline boundaries, never contended per row.

### Evidence

- A change to a hot path adds or updates an allocation-budget test that measures per-thread allocated bytes with the JDK `ThreadMXBean`. It asserts the budget above for steady-state batches.
- When performance is the point of a change, run a focused, bounded JMH case with the GC profiler. Report time per operation and allocation per operation with the exact scope. Never present a smoke result as a full benchmark conclusion.

## Native format and safety

- The initial native target is Ladybug tag `v0.21.1`, storage version 47, normal non-`DESER_DEBUG` little-endian LP64 on x86-64 Linux/POSIX.
- Treat native bytes as hostile input. Bound reads and allocations before acting on declared lengths or counts.
- Reject unsupported versions, geometry, enum tags, codecs, index layouts, impossible references, malformed UTF-8 where required, and checksum mismatches.
- Never infer unknown binary fields from a newer specification.
- Initial implementation is read-only. Do not mutate, truncate, rename, delete, repair, checkpoint, or replay native database/WAL/shadow artifacts.
- Normal database open must refuse when pending WAL or shadow artifacts are present. W0 inspection does not imply recovery.
- Unsupported native content must fail deterministically before side effects. Never fabricate empty data.
- Rebuilt indexes are `I0`, not binary index compatibility. Report `NATIVE`, `REBUILT`, or `SCAN` honestly.

## Generated code safety

- Generate only from validated typed `StageIR` and trusted templates.
- Never interpolate user query text, identifiers, regexes, string values, paths, or arbitrary object text into Java source.
- Put values and handles in typed constant slots.
- Generated classes contain no static worker/query state and no buffer ownership.
- Cache keys include every semantic/configuration input required by OpenSpec. Caches are bounded and class loaders must be reclaimable or deliberately bounded.
- Keep generated methods within explicit source/bytecode budgets; split oversized stages rather than producing giant methods.
- A compilation failure may fall back only to a semantically complete scalar implementation and must remain visible in diagnostics/profiling.

## Unsupported features and prototype evolution

- Use the support-status metadata and stable `UnsupportedFeatureException` required by OpenSpec.
- A placeholder fails before allocation of durable IDs, file mutation, or publication of partial state.
- Do not silently ignore clauses, return empty results, decode guessed layouts, or emulate different semantics.
- Do not preserve obsolete internal APIs “just in case.” Remove or change them cleanly and update tests/callers.
- Do not add database migration code or on-disk Ladybug4j formats unless a later approved proposal defines them.

## Native oracle binaries

Prefer the released binaries of ladybug from
https://github.com/LadybugDB/ladybug/releases over compiling the native
project. Pick the asset that matches the pinned tag and platform (for the
initial target: `lbug_cli-linux-x86_64.tar.gz` at tag `v0.21.1`), verify the
extracted binary reports the pinned version, and record the asset URL and
SHA-256 in the fixture manifest. Compile from the pinned source checkout only
when no release asset fits (for example, a debug or instrumented oracle), and
say so in the fixture manifest when that happens.

When an oracle must see the exact query text — parser positions, string
escapes, blank lines, or error messages — use the released `liblbug` shared
library for the same tag (`liblbug-linux-x86_64.tar.gz`, C API via `ctypes`)
instead of `lbug_cli`. The `v0.21.1` shell rewrites input before
`Connection::query`: it right-trims lines, drops blank lines, decodes
`\uHHHH` escapes, and collapses trailing semicolons. The CLI remains fine for
building and inspecting databases.

## Command and async timeouts

Every potentially long-running operation carries a reasonable timeout guard:
shell commands run under `timeout`, Python `subprocess` calls pass explicit
`timeout=` arguments, and Gradle test tasks get bounded timeouts. The same
rule applies to the Java implementation itself: as the project grows async and
multi-threaded execution code, every blocking wait, future join, queue poll,
and lock acquisition must carry a finite timeout. Unbounded waits are defects;
a timeout must fire as a deterministic, diagnosable failure rather than a
silent hang.

## Testing workflow

Run the smallest useful checks first:

1. tests directly covering the changed class/package;
2. the affected Gradle subproject tests;
3. relevant architecture, golden-fixture, differential, leak, or generated-vs-scalar tests;
4. broader tests only when justified.

Once the wrapper exists, use the checked-in `./gradlew`; do not depend on an arbitrary system Gradle. Follow stage-01 standard commands rather than inventing competing scripts. Before reporting a change complete, both of these bounded repository-wide gates must pass:

```bash
timeout 600s ./gradlew checkFormat --no-daemon
timeout 600s ./gradlew check --no-daemon
```

Run focused tests first; these commands are the final formatting and full-build gates, not a substitute for package-specific validation.

For native behavior, prefer small deterministic fixtures. For execution behavior, include empty, null, tail, sliced/misaligned, dense, sparse, cancellation, and close-order cases as applicable. Every generated/vector operation needs scalar differential coverage.

Do not weaken or delete a test merely to make an implementation pass. Fix the implementation or document a verified specification correction.

## Benchmark limits for local/agent runs

Do **not** run expensive benchmark or fuzz workloads by default. The maintainer runs full evaluations on AWS.

Do not locally launch without explicit user approval:

- the full 30-query warm/cold benchmark matrix;
- SF1 generation or repeated full-database rebuilds;
- multi-hour JMH suites;
- exhaustive codec/index/selection matrices;
- large randomized fuzz budgets;
- long soak, class-loader churn, or peak-RSS campaigns;
- commands expected to take more than a few minutes, consume substantial disk/RAM, or rebuild the full native project repeatedly.

It is fine to run quick smoke benchmarks, one or two representative queries, small fixtures, focused JMH cases, and short seeded fuzz checks. Keep performance tests bounded and report their exact scope; do not present a smoke result as a full benchmark conclusion.

When a change needs heavy validation, add or update the reproducible command/configuration, run a small smoke check, and clearly report that the full AWS matrix was not run.

## Stage completion and git hygiene

OpenSpec state and git state are different things. Archiving a change under `openspec/changes/archive/` does not deliver it. A stage counts as done only when one atomic commit contains:

- the implementation and its tests;
- committed fixtures with their manifests;
- the archived change documents and any synced `openspec/specs/` deltas;
- the regenerated `support-matrix.json` and `build-manifest.json`.

Never commit dependents without the code they reference. A commit where tracked code imports untracked classes, or whose committed support matrix claims behavior the committed code cannot perform, is a broken delivery even when the working tree builds. Before reporting a stage complete, run `git status --porcelain` and confirm nothing belonging to the stage is left untracked, and verify that the committed tree alone — not the working tree — builds and passes its tests. A green working-tree build says nothing about what a fresh clone sees.

## Before finishing a change

- Confirm the implementation belongs to the requested OpenSpec stage.
- Check module dependency direction and avoid later-stage dependencies.
- Verify ownership and failure cleanup on every path.
- Verify unsupported paths fail explicitly before side effects.
- Run focused correctness tests and `git diff --check`.
- Confirm the change is fully committed: `git status --porcelain` shows no untracked implementation, fixture, spec, or manifest files belonging to the change, and the committed tree builds and passes its tests on its own (see "Stage completion and git hygiene").
- Do not run heavy benchmarks unless requested.
- Report files changed, tests run, and important tests intentionally not run.
