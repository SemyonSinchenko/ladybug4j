# code-rules Specification

## Purpose

Code rules that architecture tests check: the human-owned contract surface and its hash guard, exhaustive switches over closed domains, one definition per format fact, hot-path allocation, loop and method-size budgets, and module dependency direction.

## Requirements

### Requirement: Contract package and file shape
The human-owned contract surface SHALL be the package `io.github.semyonsinchenko.ladybug4j.common.contract` in `common`. A contract file SHALL reference only `java.lang` and contract-package types, and SHALL declare only enums, records, and final holder classes with a private constructor, whose fields are enum constants, private final enum fields, record components, or `static final` constants, whose methods only return one field, and which contain no control flow.

#### Scenario: Contract file references a non-contract type
- **WHEN** a contract file imports or references a type outside `java.lang` and the contract package, such as `java.util.List`, an Arrow class, or `common.compat.StableCode`
- **THEN** the contract-surface architecture test fails naming the file and the referenced type

#### Scenario: Behavior in a contract file
- **WHEN** a contract enum gains a method that computes a value, a `switch`, `if`, loop, `throw`, a static initializer with logic, or a mutable or non-final field
- **THEN** the contract-surface architecture test fails naming the file and member

#### Scenario: Accessors return their field
- **WHEN** every public instance method of every contract enum constant is invoked
- **THEN** each one returns exactly the value of the private field with the same name

### Requirement: Human-owned file list and hash
The contract package SHALL contain a committed `HUMAN_OWNED` file listing, one name per line, every Java source file of the package and no missing file, and a committed `contract.sha256` in `sha256sum` format with exactly one line for `HUMAN_OWNED` and one per listed file, sorted by name. A test SHALL recompute the SHA-256 of each file's raw bytes and fail on any mismatch, missing line, or extra line.

#### Scenario: Unlisted file or stale entry
- **WHEN** a Java file is added to the contract package without a `HUMAN_OWNED` line, or `HUMAN_OWNED` names a file that does not exist
- **THEN** the contract-surface guard test fails naming the file or entry

#### Scenario: Contract file edited without a hash update
- **WHEN** any byte of a listed contract file or of `HUMAN_OWNED` changes and `contract.sha256` is not updated
- **THEN** `./gradlew check` fails naming the file whose hash differs, and `sha256sum -c contract.sha256` reports every line `OK` on an unchanged tree

### Requirement: One definition of each format and limit fact
Every fact in the contract native format and limits files SHALL have exactly one definition. No module SHALL keep its own constant, literal copy, or switch for such a fact. Structure-specific offsets, record codes, tags, and per-decoder input bounds SHALL stay next to their decoder and fixture tests.

#### Scenario: Decoder bounds stay local
- **WHEN** the catalog, WAL, and index decoders bound a declared string or payload length
- **THEN** each uses its own named bound next to its decoder, with its existing fixture tests and diagnostic text

### Requirement: Exhaustive switches over closed domains
A main-code `switch` over an enum or sealed type SHALL have no `default` arm, `case null, default` included, and SHALL handle each constant or permitted subtype by its own label; a `switch` statement over an enum SHALL name every constant. An architecture test in `./gradlew check` SHALL check this over the main sources of every Java subproject except generated sources, using only the JDK, with no allowlist and no new build or test dependency.

#### Scenario: Default arm over an enum or sealed type
- **WHEN** a main-code switch over an enum selector such as `LogicalTypeId`, or a pattern switch over a sealed type such as `LogicalOperator` or `WalRecord`, has a `default` arm, including one a guarded case seems to require
- **THEN** the build fails with the gate's report naming the source file, line, and selector type

#### Scenario: Statement switch missing a constant
- **WHEN** a main-code `switch` statement over an enum names only some constants and has no `default`
- **THEN** the gate fails naming the file, line, selector type, and the missing constants, while a statement switch listing every constant, some with empty bodies, is accepted

#### Scenario: A new contract constant
- **WHEN** a constant is added to a contract enum such as `PhysicalTypeId`
- **THEN** compilation or the gate fails at every main-code switch over that enum that does not handle it

#### Scenario: Gate canaries and dependencies
- **WHEN** the gate's self-test analyzes in-memory sources with a `default` over an enum, a `default` over a sealed interface, a statement switch missing a constant, and a `default` over an `int`, and the dependency lockfiles are read
- **THEN** it reports exactly the first three, each with its line and selector type, and no Error Prone or other static-analysis artifact appears in the lockfiles

### Requirement: Open domains and raw native codes
A `default` arm SHALL remain only over an open domain (primitive, boxed primitive, `String`, or non-sealed class selector) and SHALL throw a deterministic exception or return a value that only means "unknown". A switch over a raw native code whose domain a contract table or local enum closes SHALL instead switch on that enum, decoded once at the read boundary, where an unknown code fails with a format error naming it.

#### Scenario: Unknown fixed width in a join payload or row buffer
- **WHEN** a hash-join payload or row-buffer column declares a fixed width other than 1, 2, 4, or 8 bytes
- **THEN** the operation fails with a deterministic exception naming the width, and the gate does not report switches over `int`, `char`, `String`, or `Object` selectors with a `default`

#### Scenario: Unknown raw native code in a diagnostic rendering
- **WHEN** a format or WAL inspection report renders a raw native code that no table declares
- **THEN** it renders the raw code in the stable fallback text that the inspection golden tests pin

#### Scenario: Decoders switch on decoded types
- **WHEN** the catalog, storage-metadata, column, index-key, and WAL payload decoders branch on a physical or logical type, or a column predicate's comparison kind is created, evaluated, or rendered
- **THEN** they switch on `PhysicalTypeId`, `LogicalTypeId`, or an enum carrying the native `ExpressionType` code with no `default`, and an undeclared serialized type, compression, or WAL payload code fails with a format error naming the code

### Requirement: Hot method size budget
Every method of a listed hand-written hot class (operators, storage decode, hash table, aggregate, sort and selection loops in `processor`, `storage`, `common` and `function`) and of its nest members SHALL compile to at most 1,000 bytes of bytecode, checked by an architecture test that reads the class files. Constructors, class initializers, and generated code are not checked. A change that adds a hot class SHALL add it to the list.

#### Scenario: Oversized hot method fails
- **WHEN** a method of a listed hot class, or of one of its nested classes, compiles to more than 1,000 bytes of bytecode
- **THEN** the architecture check fails naming the class, the method with its descriptor, and its size

#### Scenario: Planted canary
- **WHEN** the check runs over a planted class with a method one byte above the budget, a method exactly at the budget, and a constructor above the budget
- **THEN** it reports exactly the method above the budget

#### Scenario: Listed class disappears
- **WHEN** a listed hot class is renamed or removed without updating the list
- **THEN** the architecture check fails naming the missing class

### Requirement: Module dependency invariants
Every project in `settings.gradle.kts` SHALL be a named JPMS module `io.github.semyonsinchenko.ladybug4j.<project>` with a `module-info.java` in its main sources (`build-logic` is an included build, not a project). The `requires` lines of those descriptors SHALL be the module edge table: the compiler enforces them and keeps the module graph acyclic, and no separate edge table or edge task exists. The edges SHALL keep the layering the "Preserved edges" scenario lists, and `benchmark` SHALL stay a build/support module that no module requires. A bytecode scanner SHALL check the package and member rules a module descriptor cannot express: storage code does not reference Arrow; parser code references only parser, common, the ANTLR runtime and the JDK, never `processor` or `codegen`, and exposes no generated `parser.antlr` type publicly; generated-code packages do not reference storage internals or the adapter internals; only the adapter internals reference or extract raw addresses.

#### Scenario: Project without a module
- **WHEN** a Gradle project is added to `settings.gradle.kts` without a module descriptor, or under another module name
- **THEN** the architecture check fails naming the project

#### Scenario: Preserved edges
- **WHEN** the compiled module descriptors are read
- **THEN** `common` and `regex` (module `org.safere`) require no project module, only `function` requires `regex`, `codegen` requires only `common`, `function`, `expression`, `processor`, `expression` only `common`, `function`, only `main` (and the build/support `benchmark`) require `tools` and `codegen`, and no module reaches `benchmark`

#### Scenario: Forbidden edge
- **WHEN** a reference from `processor` to `codegen`, from `tools` to `main`, or from `planner` to `storage` is added without a `requires` line
- **THEN** compilation fails, and when the `requires` line is added too, the descriptor check fails

#### Scenario: Forbidden package reference
- **WHEN** a compiled reference from storage-format code to Arrow, from `parser` to `processor`, `codegen` or a non-ANTLR library, or from generated-code packages to storage or adapter internals, or an address extraction outside the adapter internals, is injected
- **THEN** the bytecode scanner fails naming the rule

### Requirement: Steady-state allocation budget
Steady-state batch processing SHALL allocate no heap object per row, value, or edge, no native memory, and no arena per batch; per-batch heap allocation SHALL be bounded by a documented per-borrow shell constant independent of row count. Each hot component SHALL have an allocation test measuring, via the shared `AllocationBudget` helper, per-thread heap growth per extra batch, row, or bound node between two run sizes after a fixed warm-up, within a few objects, tagged `allocation`.

#### Scenario: Pooled scan, selection and packed-slice loops
- **WHEN** warmed loops scan pooled fixed-width batches through validated views, refine selections through the writer, and publish packed child slices across many batches of one chunk
- **THEN** heap allocation per batch stays within the documented shell constant (zero for selection refinement), and native allocation and arena creation per batch are zero

#### Scenario: Allocation tests run serially
- **WHEN** the build runs the allocation-budget tests
- **THEN** they run in the serial `allocationTest` task, not concurrently with other tests

#### Scenario: Node scans and CSR expansion
- **WHEN** steady-state batches of fixed-width, null-bearing, and dictionary string columns are scanned with and without a semi mask, and bound batches are expanded over high- and low-degree node sets
- **THEN** no object is allocated per row, parent, child, or header entry, no heap array, page frame, native buffer, or arena per batch, and per-batch bytes stay within the shell budget plus a documented scan-state constant, equal within tolerance for small and full batches

#### Scenario: CSR helpers and group switches
- **WHEN** a warm range count runs repeatedly, and steady-state batches and degree or count helpers alternate between or span CSR node groups
- **THEN** per-call bytes stay within the documented constant, each group switch adds at most a documented per-column open allowance, and helpers open only the header columns, plus the neighbor-ID column when a mask applies

#### Scenario: Recursive runtime
- **WHEN** a warmed recursive runtime runs on a hub with 10 000 and with 100 000 edges, and produces the same number of neighbour batches with 1 and with 2048 edges per batch
- **THEN** it allocates no object per node, entry or edge, bytes stay within a per-job constant plus the neighbour batches times the CSR scan's per-batch shell allowance, and full batches exceed 1-edge batches by at most 64 bytes per batch

### Requirement: Native segments on hot paths
Vector, selection, and stage views SHALL expose only native memory segments, including for zero-length buffers, so a kernel call site never sees a heap segment. Heap segments SHALL appear in main sources only at documented API and test boundaries.

#### Scenario: Empty views are native
- **WHEN** an empty vector, an empty selection, and an empty stage frame expose their segments
- **THEN** every segment is a native segment of length zero, and `MemorySegment.ofArray` appears in main sources only in the documented boundary helpers

### Requirement: Kernel loops read operands through local copies
The per-row loops of the generated interpreter kernels SHALL read every operand's values, validity, UTF-8 offsets, and internal-ID components, and write fixed-width results, only through final local copies of segments and bases taken once per batch. Fused stages and generated kernels SHALL load a string value's two UTF-8 offsets once per value, and SHALL keep a per-value UTF-8 range check against the data region while some producer writes interior offsets without validating them.

#### Scenario: Per-row kernel loops read local copies
- **WHEN** the generated kernel of a string, internal-ID or fixed-width-output operation, or a fused stage with a string argument, is inspected
- **THEN** segments, bases and flags arrive as parameters read once per batch, no operand or view field is read per row, and each string argument reads its range and runs its range check once per value

#### Scenario: Per-row loops over sliced inputs
- **WHEN** string equality and `CONTAINS`, internal-ID equality, a fallible `INT64 +` with nulls and an `INT128 +` run over input windows at bases 0, 3, 64 and 71 with a partial last word, under `ALL`, `INDEXED` and `BITMASK` selections, in result and filter modes
- **THEN** every selected result and survivor equals the hand-computed value

#### Scenario: Corrupt offsets of a selected row still fail
- **WHEN** a selected string row's offsets leave the data region
- **THEN** evaluation fails with the row's position and publishes no result

### Requirement: JIT-sensitive hot-loop guards
The inner loops of storage decode, validity reads, and string and comparison kernels SHALL validate their segments once per batch or page and compile without a per-element liveness, bounds, alignment, or read-only check inside the loop. Guard tests SHALL check this on the pinned JDK; their thresholds depend on the JDK version and are current defaults, not semantic rules.

#### Scenario: Profiled hot loop
- **WHEN** a query whose profile is dominated by one of these loops runs in steady state
- **THEN** memory-check leaf frames (session, bounds, alignment and read-only checks, offset computation, byte reads), not counting bulk copies, are at most 10 % of its execution samples

#### Scenario: Kernels stay stable under the JIT guards
- **WHEN** the kernel JIT guard warms the per-row kernels (an `INDEXED` selection, a string kernel, an internal-ID kernel and a fallible `+`) and the hot-loop guard runs grouped `COUNT`, `SUM` and `AVG` queries
- **THEN** no guarded method is deoptimized more than twice after warm-up, and every C2 version of a watched grouped loop stays within 16 KB

#### Scenario: Every unpack routine compiles at the profiling tier
- **WHEN** a fresh JVM whose top JIT tier is C1's profiling tier calls every generated bit-unpack routine often enough to compile it
- **THEN** no compilation of an unpack routine fails

### Requirement: No change narration in code
Comments in the Java and Kotlin sources of the subprojects SHALL NOT explain code by an OpenSpec change number, a stage number, or a design or task id; they state the invariant, layout fact, ownership rule or measured reason itself, with its scope. The human-owned contract package and its tests are exempt, because contract provenance cites change ids of `openspec/history/changes.md`. An architecture test run by `check` SHALL enforce this for comments; string literals are not scanned.

#### Scenario: Narration in a comment fails the check
- **WHEN** a comment in a subproject source outside the contract package contains `change 46`, `Change 135.23` or `stage-05`
- **THEN** the architecture test fails naming the file, the line and the citation

#### Scenario: Strings and contract provenance are not scanned
- **WHEN** a string literal contains `change 71`, or a contract test comment names the change that authorized a contract row
- **THEN** the architecture test passes
