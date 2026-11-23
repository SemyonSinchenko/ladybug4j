# Proposal

Depends on: 135-17-diverge-from-native-defects (its predecessor in the order); 105 and 106 (archived: one
per-value definition per operation, the emitter); 135-11-validate-aggregate-and-gather-loops-per-batch and
135-14-reduce-integer-min-max-over-contiguous-batches (the loops already fixed one by one). Added by the
maintainer on 2026-11-20, before change 136.

## Why

Every operation has one per-value definition (kernel-emitter:8 "One per-value definition per scalar
overload"), and both the interpreted loops and the fused stages call it. The definitions read their
operands through `VectorView` getters. The view's fields are mutable, so C2 reloads them on every access
and keeps a session and bounds check per value:
- `bit` 13-21 %, `checkValidStateRaw` 15-16 %, `column`/`region` 12-17 % of the measured profiles (change
  135.11 design);
- change 135.10: "A generated stage that inlines those methods keeps the checks";
- the same kernel ran about 4,900 samples inside a generated region against 1,450 in the interpreter
  (change 134 design);
- stored-key null checks were 18-25 % of grouping (change 135.3).

Changes 135.11 and 135.14 fixed this loop by loop. Change 136 generates hash, aggregate and top-k stages
from these definitions; without this change its stages inherit the checks.

## What Changes

- **Definitions operate on primitive values.** A per-value definition receives primitive operands (and
  their validity where its semantics needs it) and returns a primitive or writes through a primitive
  output slot. It never calls a vector, view, lease or segment accessor.
- **Operand access belongs to loops.** The interpreted loops and the emitter read operands from final
  local `MemorySegment` copies, validated once per batch (lease state, bounds, offsets), with primitive
  counted loops (AGENTS.md "Validate once per batch, then loop raw").
- **The definitions keep their one-definition property:** the row reference evaluator, the build-time
  kernels and the fused stages call the same bodies.
- **Checks:** an architecture test fails when a definition method references `VectorView`, `ValueVector`
  or `BufferLease`, or a view or vector accessor. `MemorySegment` stays allowed only as the byte range of a
  string operand (kernel-emitter:9, scenario "Strings are byte ranges"), and the bounded borrowed structural
  access of `LIST`, `ARRAY`, `STRUCT`, `MAP` and `UNION` operands stays as it is (maintainer, 2026-11-20); the hot-loop JIT guard (change 132) covers the rewritten loops.
- **Measurement:** JMH smoke with the GC profiler on the kernel loop benchmarks, and one AWS cell (typed
  `medium` core, interpreted and eager, against native) to confirm the interpreted path does not regress
  and the fused path loses the per-access checks (perfasm of one fused stage before and after).

## Non-goals

Generated hash, aggregate and top-k stages (change 136); Vector API kernels (decision records).

## Capabilities

### Modified Capabilities
- `codegen/kernel-emitter`: "One per-value definition per scalar overload" (primitive operands).
- `common/vector-memory`: "Hot loops without per-access memory checks" (definitions included).

## Impact

`function`, `expression`, `codegen`, `processor`; the generated build-time kernels (regenerated).
