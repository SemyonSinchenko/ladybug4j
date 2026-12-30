# Proposal: Stabilize the nested pool shell allowance test

Status: draft stub, from change 403 (2026-12-30); not implemented; unplaced.

## Why

`NestedPoolReuseTest.warmedNestedBatchesStayWithinTheSchemaNodeShellAllowance` (`common`, JUnit tag
`allocation`, run by `allocationTest` in `slowCheck`) failed in a full `slowCheck` on the
maintainer's laptop container (2026-12-30) with

    nested pooled batch allocated 3016 heap bytes; shell budget is 2976

40 bytes over `DataChunkPool.borrowShellBudgetBytes(SHAPE)`. Run alone
(`./gradlew :common:allocationTest --tests '*NestedPoolReuseTest'`) three times, it failed once and
passed twice, so it is not caused by load alone. Change 403 touched only `processor`, which `common`
does not depend on; neither this test nor `DataChunkPool` differs between the 403 tree and `main` at
`ab22f43`.

The test asserts two things: that the per-batch bytes do not grow with rows
(`AllocationBudget.assertRowCountIndependent`, with the helper's tolerance) and that the absolute
per-batch bytes of the 2,048-row cycle stay within the schema's shell allowance. Only the second,
absolute assertion failed, and it has no tolerance. 40 bytes is one or two small objects, which
points either at an object that is allocated only sometimes (a lazily created shell, a grown scratch
array, a JIT state in which escape analysis does not remove an allocation) or at a budget constant
set exactly at the measured value.

## What Changes (candidate)

1. Find the 40 bytes: repeat the test under JFR allocation sampling (or `-XX:+PrintCompilation`
   with a counting run) until it fails, and name the allocation site.
2. If it is a real per-batch allocation in `DataChunkPool` borrow or nested view preparation,
   remove it (the hot-path rule forbids it beyond the documented shell constant).
3. If it is JIT-state variance of a documented shell object, decide with the maintainer whether the
   absolute assertion takes the `AllocationBudget` helper's tolerance. The budget itself is not
   raised (AGENTS.md: "never a raised budget").

## Gate

The test passes 20 of 20 runs alone and inside `slowCheck`.

## Scope

common (`DataChunkPool`, nested vector views) and its test.
