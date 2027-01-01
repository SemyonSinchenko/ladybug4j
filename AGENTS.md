# Ladybug4j Agent Guide

## Purpose and current state

Ladybug4j is a pure-JVM, read-only graph query engine (Cypher) with pluggable storage. Native Ladybug databases (`v0.22.1`, storage version 49) are its first storage provider and native Ladybug is its reference oracle for format and for semantics native gets right. It ships a companion Python package (`python/`) that embeds the JVM, offers a TUI, and returns Arrow results. Code generation is the project's research thesis: one kernel definition feeds a build-time generated interpreter and query-specific fused stages, and execution tiers between them adaptively. The direction set on 2026-12-10 is: a public SPI for storage providers, functions and optimizer rules that the built-ins use themselves; more storage formats (icebug-disk and Apache GraphAr first); several native storage versions through pinned format profiles; a small public API; Arrow/Parquet type breadth including spatial data; and plans beyond native that play to fusion and code generation. A small dependency footprint and no native code in the engine are product requirements. The current goals, in order (2026-12-13): geomean parity with native on LDBC and LSQB on a warm JVM; finding and proving where code generation, fusion and aggressive optimization win outside join-heavy suites, which every engine is already tuned for; and a catalog of opt-in rules and flags, each with the scenarios where it pays and where it does not. Every mechanism still earns its place through measurements, and a mechanism that loses its gate is narrowed or removed.

History: 182 changes were implemented between 2026-10-12 and 2026-12-10, first as a native-parity port, then with code generation as the thesis. On 2026-12-11 their archive directories were removed from the tree. `openspec/history/changes.md` indexes every one of them (contract rows cite change ids from it), `openspec/history/decisions.md` keeps the decisions that still explain today's code, and `openspec/history/measurements.md` keeps the measurement tables worth having. Git history before the reset may be squashed. Work proceeds as one sequential series of changes in the order table of `openspec/README.md`; new changes take the next free number listed there.

Do not trust any prose, including this guide, for what exists today. `support-matrix.json` is the authoritative list of capability claims. `openspec/specs/` is the record of what is binding. `openspec/history/` is non-normative: it explains past decisions and does not instruct current work.

## OpenSpec is the source of truth

- OpenSpec is the single source of rules. The main specs (`openspec/specs/**/spec.md`) hold the binding constraints as requirements with BDD scenarios. `openspec/README.md` fixes the target, change order, and cross-cutting invariants. This guide covers the working process.
- The committed OpenSpec tree describes the whole state of the project. Everything an agent needs must be derivable from a fresh `git clone`: OpenSpec, code, tests, committed fixtures with their manifests, and `support-matrix.json`. When facts are missing, spend the extra time and tokens to collect them from these sources; never rely on files that a clean clone does not have.
- `docs/` is narrow documentation for humans, and nothing in it is normative. Agents write to `docs/` only when the user explicitly asks for a specific document.
- `docs/not-for-humans/` holds the maintainer-approved exceptions: committed documents that a test or a roadmap invariant needs but that cannot be expressed as requirements with scenarios. `docs/not-for-humans/INDEX.md` lists every file with its purpose, its consumer, and why it cannot be a requirement. A new file there needs the maintainer's explicit approval and its index entry in the same change. Keep the set small enough to audit; it is never a place for notes, findings, or measurements.
- `README.md` files are for humans. Agents do not put notes, findings, status, or measurements into them, and change them only when the user asks.
- Agent scratch goes into `.agents-memory/` at the repository root, and nowhere else. It is git-ignored. It holds notes, findings, inventories, audit tables, helper scripts, and local measurements (for example JMH runs on the maintainer's laptop) that should survive between sessions or stages. Never create notes, reports, or analysis files anywhere else in the tree: not in change directories, not in test resources, not as `*.md` next to code.
- `.agents-memory/` is never authoritative. It may be missing, stale, or wrong. It is a hint for where to look, not evidence: re-verify any fact from it against the committed sources before acting on it, and never let it override OpenSpec. Nothing committed may reference it, and no build or test may read it.
- A fact that must survive and bind future work becomes committed state: a requirement with a scenario in a spec delta, a test, or a fixture manifest entry. A change directory contains only its OpenSpec artifacts (`proposal.md`, `design.md`, `tasks.md`, `specs/`). A decision a change takes, with the numbers behind it, goes into that change's `design.md`; the binding outcome goes into a spec delta. Native format facts verified at the tag go into `fixtures/native-v49/provenance/` next to the fixtures they support. Older archived changes may mention evidence files that now live only in `.agents-memory/` or nowhere; that is expected.
- A constraint that a scenario can check belongs in a spec, not in prose, comments, or `docs/`.
- **Stop on contradiction.** Sometimes, while planning or implementing, you find that two sources disagree. The sources are: a user request, a change proposal, design, or tasks, a main-spec requirement, this guide, existing code or tests, and pinned native behavior or fixtures. When that happens:
  - stop immediately, before writing code or artifacts that depend on the conflict;
  - escalate to the maintainer with the conflicting texts quoted (file and line), and your recommended resolution with its reason;
  - never choose the convenient interpretation silently, and never edit a main spec to remove the conflict on your own initiative.
- **Name changes by type, label, subsystems and description.** A change directory (and its change id) is `<number>-<type>-<label>-<subsystem>[-<subsystem>...]-<description>`, all lowercase ASCII, fields and words separated by single hyphens (maintainer rule of 2026-12-31). Example: `496-perf-execution-planner-binder-filters-after-pass-through-with`.
  - `number`: the next free number from `openspec/README.md` (or the sub-number the maintainer assigns, such as `411-12`).
  - `type`: exactly one of `bug` (wrong results, errors, crashes, leaks, a broken contract), `perf` (same results, faster or leaner), `feat` (a new capability or surface), `chore` (tests, tooling, benchmarks, fixtures, refactoring, process, documentation for agents).
  - `label`: exactly one concern the change serves: `cypher` (query language surface and semantics), `execution` (plans and query performance), `codegen` (generated kernels and stages), `runtime` (scheduling, memory, spilling, threads, lifetime), `storage` (formats, providers, native layout), `api` (Java, Python, server, Bolt and Arrow surfaces), `benchmark` (workloads, harness, gates), `repo` (build, CI, OpenSpec process). A change that needs a label not in this list adds it here in the same change, with the maintainer's approval.
  - `subsystem`: one or more single-word component names, most affected first, from the Gradle subprojects (`parser`, `binder`, `catalog`, `planner`, `optimizer`, `function`, `expression`, `processor`, `storage`, `graph`, `codegen`, `main`, `arrow`, `bolt`, `server`, `benchmark`, `tools`) or `python`, `memory`, `fixtures`, `openspec`. Name the planner for join-order, estimate and cost work even when the code lives in the optimizer module.
  - `description`: two to six words saying what changes, not why; no change numbers, no query names unless the change is about that query.
  - Ids of implemented changes in `openspec/history/` keep their old form; open and draft changes are renamed only when the maintainer asks.
- **Change constraints through spec deltas.** A constraint changes through a change's spec delta (`ADDED`/`MODIFIED`/`REMOVED` requirements), synced into the main specs when the change is archived. Main specs are edited outside a change only when the maintainer directs it.

## Rules learned from the first 182 changes

- **Follow-ups become draft stubs.** A follow-up, deferred idea or open question that a change hands to the maintainer becomes a draft change directory (a `proposal.md` stub with its evidence) in the same change, listed in the roadmap's backlog. Free text in a design is where ideas were lost.
- **Native is the oracle, not the specification.** Copy native behaviour for format and for semantics native gets right. Do not copy a native defect, a native performance limit, or a native plan choice because it is native; record a known defect in `fixtures/native-v49/provenance/upstream-defects.md`.
- **Name the scope of every measured conclusion.** A rule or default derived from a measurement states its scope (host and CPU type, idle-state setting, scale, workers, forks, warm or cold, workloads) and what would re-open it. One query, one scale, one session, a laptop or a JMH-only result never becomes a project rule. Compare against native and against the same tree in the same session (a HEAD-vs-HEAD noise cell), with at least four forks per cell where forks are used.
- **Kill ideas by their best implementation, not by a first prototype.** A rejected mechanism records whether the prototype was a fair implementation; an unfair one leaves the idea open.

## Two audiences: write for people or for agents, never both

**Every piece of text has exactly one audience. Decide which before you write it.** Agents can read the source; people cannot be expected to. Never make people read text written for agents.

**Written for people:** `--help` and usage text, prompts, error messages and log lines a user sees, TUI text, `make help`, public Python API docstrings, `README.md` files, and `docs/` except `docs/not-for-humans/`.
- Say what it does and what the user can do, in plain words. Keep it short; prefer an example over an explanation.
- Leave out internals: JVM flags such as `-Xmx` or `-XX:…`, class and module names, change or stage numbers, spec wording, implementation status narration ("validated, but…"), and how a value is split or mapped inside the engine.
- State defaults and limits in user terms ("80% of available memory", "not used yet").
- When an internal detail matters, keep it where agents read it: a field in the code table, a comment, Javadoc, or a spec. For example, each `ladybug4j` CLI option names its engine or JVM target in `OPTIONS`, and `--help` never prints it.

**Written for agents:** OpenSpec (proposals, designs, tasks, specs), this guide, any `SKILL.md`, `docs/not-for-humans/`, `.agents-memory/`, code comments and internal Javadoc, test names and messages, fixture manifests, and `support-matrix.json` text. Here, precise and complete beats short.

If a spec dictates people-facing text that reads as written for agents, follow the spec and point the conflict out to the maintainer; do not reword it silently.

Optimize for:

1. semantic correctness;
2. explicit native-memory lifetime;
3. native graph/storage behavior;
4. human-readable code;
5. measured performance.

Do not add production ceremony that the prototype does not need. In particular, do not add migration frameworks, rolling-upgrade support, compatibility shims, deprecated aliases, or complicated backward-compatibility paths unless the user explicitly requests them. A public extension point (SPI) is allowed only when the roadmap schedules it and the built-in implementations use the same SPI in the same change (no SPI without an in-tree implementation, no second internal path beside it). Internal Ladybug4j APIs may change freely; update callers and tests in the same change.

The project is a research prototype at version 0.0.0.x, and its shape changes on the fly. No API is stable yet, including `main` (`Database`, `Connection`, `PreparedStatement`, `QueryResult`, `DatabaseOptions`), the Arrow export contract, and the Python package API. Change them like internal APIs, and update callers and tests in the same change. Do not produce compatibility-tracking artifacts of any kind:
- no `CHANGELOG.md` or other changelog file;
- no migration notes, upgrade guides, or "breaking changes" sections;
- no deprecation notices, deprecated aliases, or backward-compatibility paths;
- no change-proposal tasks or design sections that call for any of the above.

A change's own proposal, design, and spec deltas already record what it changes, including visible diagnostic or `support-matrix.json` text. That record is enough.

This does **not** relax native-format correctness. Compatibility with the pinned Ladybug source is an explicit, fixture-tested contract and must never be approximated.

## Sources of truth

Read these before implementing a change:

1. `openspec/README.md` — normative architecture, target, capability levels, change order, and invariants.
2. The main specs under `openspec/specs/` for every capability the change touches.
3. The relevant `openspec/changes/<number>-<type>-<label>-<subsystems>-<description>/` proposal, design, and tasks, and the entries of `openspec/history/decisions.md` for the areas it touches.
4. Ladybug tag `v0.22.1` source and generated golden fixtures for native behavior.
5. `fixtures/native-v49/` manifests and `fixtures/native-v49/provenance/` for native format facts already verified at the tag.

If prose, pinned source, and fixtures disagree, stop and investigate. Do not guess a layout or silently choose the convenient interpretation. Record the resolution in a spec delta or a fixture manifest.

Work on exactly one change at a time, in the order table of `openspec/README.md`. Do not start the next change until the current one is archived. A change may use only the implemented baseline (everything indexed in `openspec/history/changes.md`) and changes earlier in the order table. Do not solve a dependency by quietly implementing a large part of a later change. If a dependency is missing, stop and propose a new change to the maintainer, who assigns it the next free number and its place in the order table.

## Repository boundaries

- Root project code follows the native-shaped Gradle subprojects and packages listed in `openspec/README.md`.
- `ladybug/` is the upstream source/oracle checkout. Do not modify it as part of Ladybug4j implementation unless the task explicitly asks for an upstream patch or fixture-only instrumentation. Its nested `AGENTS.md` applies inside that directory.
- The Java build must not require the `ladybug/` checkout at runtime.
- `python/` holds the companion Python package. It embeds the JVM in-process (JPype) and receives results only through the Arrow C Data Interface. It does not use a socket protocol, and it does not reimplement engine behavior in Python. Python-side code owns argument parsing, JVM startup flags, and the TUI. Engine semantics stay in Java.
- One base feeds both the Python API and the TUI. The Java `ClientSession` facade is primitive-in and Arrow-out, with opaque `long` handles checked against a session table. `ladybug4j._bridge` is the only Python module that imports `jpype`. The public Python API and `ladybug4j.tui` never touch Java objects; the TUI uses only the public Python API.
- FFI discipline:
  - Follow the Arrow C Data Interface member-allocation rule. The consumer (pyarrow) allocates only the top-level base structs (`ArrowArrayStream`/`ArrowArray`/`ArrowSchema`). Java, the producer, allocates and owns every buffer, child struct, dictionary, string, and `private_data` they point to, and frees them only from its `release` callback. Import happens in the same call; on import failure the bridge calls `release`.
  - No raw address is stored after import, and Java never retains a pointer to Python-owned memory.
  - The release callback is the only way ownership returns; release paths are thread-safe, non-blocking, and never call into Python.
  - Exported buffers are read-only result buffers, never mapped pages or spill mappings.
  - The JVM is never destroyed while exports are live.
  - Every change touching the bridge adds stress tests: release order, release from foreign threads, GC-driven release, exit with live arrays, and cancellation.
- Optional integrations (for example a JGraphT adapter) live in their own Gradle subproject. Core modules must not depend on them.
- Generated ANTLR sources, generated fixtures, and generated benchmark artifacts must be reproducible. Do not hand-edit generated output.
- Preserve upstream license notices and provenance for copied grammar, source fragments, workloads, and fixtures.

## Java style: simple and readable

Prefer straightforward Java over framework-shaped or “enterprise” Java.

- Use small concrete classes, records for immutable data, enums for stable finite values, and ordinary methods.
- Introduce an interface only for a real boundary: multiple implementations, an ownership boundary, a backend contract, or a useful test seam.
- Prefer explicit control flow and data flow over reflection, annotations with hidden behavior, service locators, dependency-injection containers, or runtime classpath discovery. Exception: a scheduled public SPI may be discovered through the platform `ServiceLoader` (JPMS `provides`/`uses`), with explicit registration still available.
- Avoid an interface/abstract base/factory/builder/implementation stack for one concrete type.
- Avoid deep inheritance, visitor hierarchies where a clear switch is enough, generic repository layers, DTO-to-DTO mapping chains, and speculative plugin APIs (a scheduled SPI that the built-ins use is not speculative).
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

### Human-owned contract surface

Changes 28–29 create the contract files (`contract` package: `Types.java`, `NativeFormat.java`, `Limits.java`, and any file listed in `contract/HUMAN_OWNED`). They are owned by the maintainer:
- They contain only enums, records, and `static final` constants. An architecture test checks this.
- Do not change them unless the user explicitly asks for that contract change. A test checks the committed `contract.sha256`; never update it on your own initiative. If a task seems to need a contract change, stop and propose it.
- Every behavioral `switch` over a contract enum or a sealed type is a switch expression or pattern switch with no `default`, so the compiler reports every place a contract change affects. `default` is allowed only for open domains, such as raw native codes read from bytes, and must then fail deterministically or return a value that only means "unknown" (never a member of the closed domain).
- Structure-specific binary offsets stay next to their decoder and its fixture tests. They do not belong in the contract surface.
- Physical types stay a closed domain. Logical types may gain one open `EXTENSION` form (a logical name over an existing physical type, with its handlers), once a scheduled change and the maintainer's contract edit introduce it; switches over physical types stay exhaustive.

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
- Code generation is an execution backend. It must not replace binding, graph planning, CSR, indexes, storage decoding, or blocking operators. It may run inside them only as a borrowed kernel behind a visible operator, and only once a change with its own requirement, tests and gate introduces that kernel: extend kernels (change 135.2's kernel was reverted; changes 135.16 and 135.21 measure it again), recursive step kernels (change 150), and hash and aggregate stages (change 136).
- Graph-native CSR, dense IDs, selection vectors, multiplicity, packed expansion, factorization, SIP, and specialized count/existence operators remain first-class.
- Do not flatten factorized data or compact a selection merely to simplify an implementation. Such materialization must be explicit, justified by the consumer/cost model, and measured.
- Distinguish generated-block boundaries, physical-operator boundaries, and pipeline/task boundaries.
- Use one runtime hierarchy:
  - `ValueVector` supplies the column/buffer-view role;
  - `DataChunk` is one batch and row/factorization domain;
  - `ResultSet` groups chunks, multiplicities, and factorization domains;
  - `CompiledStage` borrows those views directly.
- Do not introduce a second owning `Batch`/column hierarchy.
- Every operation has exactly one definition. Until change 105 lands, scalar execution is the semantic oracle and complete fallback; implement and test scalar semantics before or with a generated/vector path. From change 105 on, an operation is a per-value method of the kernel contract, the row reference evaluator is the semantic oracle, the build-time generated kernels are the complete fallback, and fused stages come from the same emitter. Never hand-write a second implementation of an operation for one backend.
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

- Every native buffer has exactly one owner and zero or more retained leases. Owners and leases are logical authorities: closing is idempotent, access through a closed lease fails deterministically, bytes are accounted by pool, and leaks are reported.
- A lease is the authority to access its bounded `MemorySegment`. A segment must never outlive its lease; the checked-lease lifetime mode detects violations.
- `MemoryOwner.close()` is idempotent: it rejects new leases, releases the owner's root reference, and defers physical release until the last retained lease or publication retain closes.
- Physical lifetime belongs to a region where one applies: an execution (the `EXECUTION_REGION` mode of execution governors) or a client-result stream (the `RESULT_STREAM_REGION` mode of result governors). Region members share one segment scope per execution or per stream epoch. Closing a member's last authority only marks its slice closed: its bytes stay reserved, are never handed out again, and are physically released when the execution ends or the epoch closes, after that scope closed. A stream epoch retires when its closed bytes reach the retention cap and closes when its last member is released.
- Spillable state that an operator spills or drops as a whole (one run) lives in a spill-unit scope. Under an execution region its buffers below the size threshold share one segment scope per unit, within a unit cap of a quarter of the query's limit for all members (no floor, unlike the region's cap) and a quarter of that for grown ones. A closed member's bytes stay reserved until the unit closes; the unit closes when its scope has closed and its last member is released, so a spilled run returns its memory before the execution ends.
- A buffer gets a segment scope of its own only by a rule counted by reason: a first allocation at or above the execution region's size threshold, a request at or above a stream region's retention cap, an allocation past the execution region's cap (for a grown buffer, once it would pass the cap), a region chunk over the limit, an adopted Arrow buffer, spillable state outside a spill unit (or past the unit caps), and every buffer of a governor without a region (page cache, derived structures, statement-retained chunks).
- Execution-region and spill-unit members are never published or transferred to a result. Result-stream members may be published to Arrow exports but never move to another result.
- Scope closure must report outstanding non-result leases as leaks. A region that ends with open members reports them as a leak and keeps its bytes.
- A result batch's close or its Arrow array's release marks its slices closed. The release that empties an epoch closes it on the releasing thread, without waiting on a lock held across execution or I/O and without calling into Python.
- A batch/chunk closes its leases exactly once.
- Generated stages borrow input/output buffers. They do not close, retain indefinitely, or own them.
- A task must retain every buffer before publishing work to another thread.
- A client result is a stream whose production lives until it ends or is closed; every batch taken from it owns independently retained leases and remains valid after query-scope, stream, and database cleanup until the batch is closed or its Arrow array is released.
- Cleaner support may log leaked client results, but cleaners/finalizers are never the normal release path.

### Arrow, FFM, and mapped storage

- Execution memory is Arrow-compatible, not owned by Arrow Java: buffers use the Arrow physical layout, and the engine's own owners and leases are authoritative. Arrow Java is optional (an adapter module, not a core dependency); where it is used, it wraps engine bytes and never owns them (maintainer decision of 2026-12-26, change 305).
- Results cross into Python through the Arrow C Data Interface. The `ArrowArray` release callback is the only way the client gives up result leases. Export must not copy fixed-width or offsets+data buffers, except the counted conversions, at the top level and in nested leaves, of INTERVAL values to Arrow month_day_nano and of UUID values to the big-endian bytes of `arrow.uuid` (maintainer decision of 2026-12-10, change 158). Factorized results are flattened at this boundary only, and the copy is counted and reported.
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

### Unified memory manager and spilling

These rules apply from change 31 (memory manager) and change 137 (spilling) onward. Before those changes, the per-query `MemoryGovernor` remains the authority.

- One database-level `MemoryManager` owns the budget. Per-query governors and worker credits draw from it. Do not create a second, independent budget or allocator.
- Every data-sized allocation — page frames, operator state, exported client results, rebuilt indexes, projected CSR graphs, and algorithm state — is leased through it under a named pool.
- Blocking operators register as spillable consumers from the start; do not write an operator that can only fail on memory pressure when the operator class supports spilling.
- Spilled data uses Arrow IPC files written from the existing Arrow-compatible buffers. Do not introduce Kryo, Fory, Java serialization, or any object serializer for operator state; state that needs one is a contract violation (it is a Java object graph).
- Spill files live under the configured spill directory, count against the disk quota, are deleted on query close or failure, and are never confused with database files. Stale spill files are removed at open.
- Waits for memory carry finite timeouts and fail with a managed memory error.

### Reuse, concurrency, and cleanup

- Reuse bounded per-worker/per-pipeline buffers and metadata shells. Grow geometrically under the memory governor; do not allocate per batch when reuse is possible.
- One worker writes an output region at a time unless ranges are explicitly partitioned.
- Cross-thread publication must establish a happens-before edge through scheduler state/queues.
- On failure or cancellation, cancel siblings, join tasks, close untransferred leases and pins, discard local sink state, and return no accidentally owned partial result.
- Track native bytes, high-water marks, allocations, retains/releases, page pins, wrappers/views, compactions, and copied bytes.

## Hot paths: object graph, GC pressure, and allocation

These rules apply to all new code and to every change that touches existing code on a hot path. If existing code violates them, fix it in the change that touches it or record a REF finding. Do not copy such patterns.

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
- Keep one hot loop per hand-written hot method; a method with loops per type or flavor dispatches once and calls one small method per loop. Every method of the hot classes listed in `HotMethodSizeArchitectureTest` stays within its bytecode budget (1,000 bytes; constructors and class initializers excepted), and a change that adds a hot class adds it to that list.
- Do a dispatch per page or per batch, not per value. Keep call sites monomorphic: for example, do not mix heap and native `MemorySegment` implementations at one kernel call site.
- Build exception messages only on the failure path. A diagnostic must not cost anything when no error occurs.
- Prefer word-at-a-time bit manipulation and bulk little-endian loads over byte-by-byte assembly or per-value division and modulo.
- Counters and profiling state are worker-local primitives, merged at morsel or pipeline boundaries, never contended per row.

### Evidence

- A change to a hot path adds or updates an allocation-budget test. The test measures, with the JDK `ThreadMXBean`, the growth of per-thread allocated heap bytes per extra batch, row or bound node between two run sizes, after a fixed warm-up, through the shared `AllocationBudget` helper. It asserts the budget above with the helper's tolerance of a few objects, never a raised budget, and carries the JUnit tag `allocation`, so it runs in the serial `allocationTest` task, part of `slowCheck`.
- When performance is the point of a change, run a focused, bounded JMH case with the GC profiler. Report time per operation and allocation per operation with the exact scope. Never present a smoke result as a full benchmark conclusion.

## Native format and safety

- The native storage provider targets Ladybug tag `v0.22.1`, storage version 49, normal non-`DESER_DEBUG` little-endian LP64. Reading further storage versions comes through pinned format profiles: each profile names its tag, its released oracle binary and its own fixture corpus, and a field is read only as that profile's verified layout defines it. Released storage versions are 39, 40, 41, 42, 43, 47 and 49 (44–46 and 48 never shipped).
- Treat native bytes as hostile input. Bound reads and allocations before acting on declared lengths or counts.
- Reject unsupported versions, geometry, enum tags, codecs, index layouts, impossible references, malformed UTF-8 where required, and checksum mismatches.
- Never infer unknown binary fields from a newer specification.
- Initial implementation is read-only. Do not mutate, truncate, rename, delete, repair, checkpoint, or replay native database/WAL/shadow artifacts.
- Normal database open must refuse when pending WAL or shadow artifacts are present. W0 inspection does not imply recovery.
- Unsupported native content must fail deterministically before side effects. Never fabricate empty data.
- Rebuilt indexes are `I0`, not binary index compatibility. Report `NATIVE`, `REBUILT`, or `SCAN` honestly.

## Generated code safety

- Generate only from validated typed `StageIR` and trusted templates (from change 105 on: the kernel emitter only).
- Never interpolate user query text, identifiers, regexes, string values, paths, or arbitrary object text into Java source.
- Put values and handles in typed constant slots.
- Generated classes contain no static worker/query state and no buffer ownership.
- Cache keys include every semantic/configuration input required by OpenSpec. Caches are bounded and class loaders must be reclaimable or deliberately bounded.
- Keep generated methods within explicit source/bytecode budgets; split oversized stages rather than producing giant methods.
- A compilation failure may fall back only to a semantically complete scalar implementation and must remain visible in diagnostics/profiling.
- New Vector API kernels and multi-flavor kernels need a decision record in `docs/not-for-humans/kernel-decisions.md` (introduced by change 124.9). Fused plain-Java stage coverage follows the change 105 coverage rule and is justified as a backend by the roadmap gates (changes 104, 135, 151, 155), not per kernel. The record shows a measured win over a plain scalar loop under C2 for the relevant densities and selections. A kernel that loses its record is removed rather than kept "just in case". Kernels with several flavors, and stages with several variants (an order, a form, or the interpreted and generated paths), choose per batch or per morsel from exact batch facts and from known facts: values measured on earlier batches, morsels or executions of the same stage. Never per row, and never from an estimate without a decision record.

## Unsupported features and prototype evolution

- Use the support-status metadata and stable `UnsupportedFeatureException` required by OpenSpec.
- A placeholder fails before allocation of durable IDs, file mutation, or publication of partial state.
- Do not silently ignore clauses, return empty results, decode guessed layouts, or emulate different semantics.
- Do not preserve obsolete internal APIs “just in case.” Remove or change them cleanly and update tests/callers.
- Do not add database migration code or on-disk Ladybug4j formats unless a later approved proposal defines them.

## Native oracle binaries

Native binaries are used to **generate and regenerate committed fixtures** (format, storage, and a small end-to-end compatibility suite). No test run by `./gradlew check` may spawn `lbug_cli` or load `liblbug`. Semantic behavior (binder, expressions, operators, planner) is pinned by self-contained unit tests over in-memory test sources. Do not add new native-captured expectations for purely semantic cases unless the native behavior is the open question, such as an error outcome, null ordering, or overflow.

Prefer the released binaries of ladybug from
https://github.com/LadybugDB/ladybug/releases over compiling the native
project. Pick the asset that matches the pinned tag and platform (for the
current target: `lbug_cli-linux-x86_64.tar.gz` at tag `v0.22.1`), verify the
extracted binary reports the pinned version, and record the asset URL and
SHA-256 in the fixture manifest. Compile from the pinned source checkout only
when no release asset fits (for example, a debug or instrumented oracle), and
say so in the fixture manifest when that happens.

When an oracle must see the exact query text — parser positions, string
escapes, blank lines, or error messages — use the released `liblbug` shared
library for the same tag (`liblbug-linux-x86_64.tar.gz`, C API via `ctypes`)
instead of `lbug_cli`. The `v0.22.1` shell rewrites input before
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

Use the checked-in `./gradlew`; do not depend on an arbitrary system Gradle. The root `Makefile` is the entry point for humans: every Gradle command a person is expected to run has a `make` target there. When a change adds such a command, add its target in the same change. Do not invent competing scripts. There are two repository-wide gates. `check` is the fast gate to run while working: it skips the tests tagged `slow` (seeded differentials, spill volume, JIT stability), the serial allocation-budget tests, and the slow pytest tests. `slowCheck` runs `check` plus all of those. Before reporting a change complete, all three of these bounded commands must pass:

```bash
timeout 600s ./gradlew checkFormat --no-daemon
timeout 900s ./gradlew check --no-daemon
timeout 3600s ./gradlew slowCheck --no-daemon
```

Run focused tests first; these commands are the final formatting and full-build gates, not a substitute for package-specific validation. A new test whose cost comes from volume or repetition rather than from a distinct behaviour carries the JUnit tag `slow` (pytest: listed in `python/tests/conftest.py`).

Tests fall into three tiers:
- **unit**: self-contained data and hand-checked expected values. This is the default for semantics.
- **golden**: Java-produced snapshots such as plans and explain output.
- **compatibility**: expected values captured from native `v0.22.1`. Required for storage/format; kept small elsewhere.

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

Once change 27 provides it, use the measurement harness, not ad-hoc scripts:
- JMH with the `smoke` preset for local runs, using the GC profiler (and the JFR profiler when attributing time);
- JFR recordings with the project's custom events for end-to-end profiles.

The `full` preset is maintainer-run.

## Change completion and git hygiene

OpenSpec state and git state are different things. Archiving a change (its history rows written, its spec deltas synced, its directory deleted; there is no archive directory) does not deliver it. A change may be delivered over several commits, but every commit must build on its own. The change counts as done only when the committed tree contains:

- the implementation and its tests;
- committed fixtures with their manifests;
- its spec deltas synced into `openspec/specs/` and its change directory removed;
- its row in `openspec/history/changes.md`, and its entries in `openspec/history/decisions.md` (and `measurements.md` when it measured something worth keeping), which are the only record of the change once its directory is gone;
- the regenerated `support-matrix.json` and `build-manifest.json`.

Never commit dependents without the code they reference. A commit where tracked code imports untracked classes, or whose committed support matrix claims behavior the committed code cannot perform, is a broken delivery even when the working tree builds. Before reporting a change complete, run `git status --porcelain` and confirm nothing belonging to the change is left untracked, and verify that the committed tree alone — not the working tree — builds and passes its tests. A green working-tree build says nothing about what a fresh clone sees.

## Before finishing a change

- Confirm the implementation belongs to the requested OpenSpec change and uses only earlier changes in the order table.
- Confirm no contradiction with a main-spec requirement remains unresolved. If you found one, you should already have stopped and escalated.
- Check module dependency direction.
- Verify ownership and failure cleanup on every path.
- Verify unsupported paths fail explicitly before side effects.
- Run focused correctness tests and `git diff --check`.
- Confirm the change is fully committed: `git status --porcelain` shows no untracked implementation, fixture, spec, or manifest files belonging to the change, and the committed tree builds and passes its tests on its own (see "Change completion and git hygiene").
- Do not run heavy benchmarks unless requested.
- Report files changed, tests run, and important tests intentionally not run.
