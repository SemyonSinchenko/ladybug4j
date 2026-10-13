# Proposal

## Why

Ladybug4j is intended as a reimplementation, not a benchmark-specific engine with unrelated abstractions. Mirroring Ladybug’s architecture keeps source analysis transferable and leaves coherent extension points for eventual full functionality while allowing benchmark-irrelevant areas to remain honest placeholders.

## What Changes

- Create Java modules/packages corresponding to native top-level layers: `common`, `parser`, `binder`, `catalog`, `function`, `planner`, `optimizer`, `storage`, `transaction`, `expression`, `processor`, `graph`, `main`, and `tools`; add `codegen` as the deliberate JVM-specific execution backend.
- Publish an architecture map linking each Java contract to the relevant `v0.21.1` C++ directories/classes and documenting intentional Java differences. Preserve Ladybug terminology such as `ValueVector`, `DataChunk`, `SelectionVector`, `ResultSet`, logical/physical operators, mapper, local/shared state, node group, CSR group, index, WAL, and transaction.
- Define immutable plan/configuration versus execution-global, worker-local, batch-local, and durable state ownership consistently with native Ladybug.
- Define stable IDs/enums/types independently from Java/Arrow ordinals. Native numeric encodings live in a compatibility package and are fixture-tested.
- Define contracts for the broad architecture, including parser statements, binder expressions, catalog entries, logical operators, optimizer passes, physical operators, storage tables/codecs/indexes, transactions/MVCC, WAL/recovery, functions, extensions, results, and APIs.
- Mark each contract `IMPLEMENTED`, `PARTIAL`, or `PLACEHOLDER`, with supported versions/types and a stable unsupported diagnostic. Placeholder methods must fail before side effects and must not return fabricated empty results.
- Keep writes, DDL execution, checkpoint application, WAL replay, recursive paths, nested/extension types, spilling, arbitrary UDFs, and broad GQL behavior as placeholders unless later proposals implement them.
- Make the execution divergence explicit: Java follows the native parse → bind → logical plan → optimize → physical map → pipeline decomposition flow; only then may `codegen` replace evaluator/virtual-call chains inside a pipeline with a `CompiledStage`. Reusable CSR, index, hash, aggregate, sort, and storage operators remain visible physical operators.
- Add architecture tests that prevent forbidden dependencies (for example storage format depending on Arrow, parser depending on processor, or generated classes depending on storage implementation internals).
- Add a generated support matrix to CLI/version output so compatibility claims derive from code metadata rather than documentation alone.

Acceptance requires all named native layers to have documented Java counterparts, dependency checks to pass, and every unimplemented public path to produce an explicit support-status error.

## Capabilities

### New Capabilities
- `architecture/ladybug-contracts`: Native-shaped Java architecture, ownership boundaries, support metadata, and safe placeholders for eventual full functionality.

### Modified Capabilities
None.

## Impact

Establishes module/package boundaries and public contracts for the whole project. Subsequent changes fill these contracts without replacing the architecture with benchmark-only special cases.
