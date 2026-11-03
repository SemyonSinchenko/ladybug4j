# Proposal

Depends on: the archived baseline only (pipeline runtime, factorized execution, generated regions).
It runs before 118-add-id-function, which is paused until this change is archived.

## Why

Change 118 found that the engine returns wrong results whenever a filter's predicate reads an
unflat group while a `FLATTEN` upstream emits tuples of another group. Over the
`csr-scan/csr-deletes-db` fixture,
`MATCH (a:del)<-[:dr]-(m:del)-[:dr]->(b:del) WHERE a <> b RETURN count(*)` returns 17 instead of
native's 34. The same query with `id(a) = id(b)` returns 5 instead of 12. Native `liblbug`
`v0.22.1` returns 34 and 12, and the hand count agrees: the live out-degrees are 6, 2, 1, 1 and 2,
so the sum of d(d−1) is 34 and the sum of d is 12.

The plan is `SCAN_NODE(m) → SCAN_REL(a, unflat group 1) → SCAN_REL(b, group 2) → FLATTEN group 2
→ FILTER a._ID <> b._ID`. `FLATTEN` hands the filter the same `a` batch once for each `b` value.
Native's `Filter` restores the `a` group's selection before it pulls the next tuple and saves it
afterwards (`SelVectorOverWriter`, `src/processor/operator/filter.cpp`), so each `b` value sees
every `a` row. Ladybug4j's `Filter` refines the selection in place and never restores it, so each
`b` value sees only the `a` rows that survived the earlier `b` values. `NodeLabelFilter` (native
`NodeLabelFiler`, same file, same save and restore) has the same omission. Reading the code shows the same in generated
regions (`GeneratedRegionState`): they publish a refined selection and do not restore it before
the next pull.

`Flatten`, `Skip` and `HashJoinProbe` already port native's save and restore through
`SelectionEdits.Saved`. The defect is that three selection-refining paths did not adopt it. This is
a wrong-result bug in archived code, and the LDBC regression set does not exercise it. It blocks
change 118's execution scenario and the LSQB q5 and q6 checks.

## What Changes

- `Filter`, `NodeLabelFilter` and the generated-region state restore the selection of the group
  they refine before pulling their input again, and save it after each pull, as native does.
  Each uses one worker-local saved-selection buffer, reused across batches.
- The saved-selection helper becomes a public processor class, so the `codegen` module can use
  it. It gets the support-matrix entry, architecture-map row and ownership classification that
  every public class needs.
- **Tests:** an end-to-end regression on `csr-deletes-db` in interpreted, eager and tiered modes
  (34, 12, 34, with both chains: `Connection` and the in-memory chain). Operator-level tests where
  one unflat batch is re-emitted under several flat tuples, for `Filter`, `NodeLabelFilter` and a
  generated region, in each selection form (`ALL`, `INDEXED`, `BITMASK`). An allocation-budget
  check for the steady state.

## Non-goals

- Changing the plan shape to match native's hash join on `m._ID`. Native's correctness does not
  depend on that join, because its filter restores the selection either way.
- `QueryPrimaryKeyLookup`: it does not rewrite the key group's selection in Ladybug4j today. Task 1
  re-checks this.
- `id()` itself, which is change 118.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `processor/pipeline-runtime`: selection-refining operators leave each re-emitted input batch's
  selection as the input published it.
- `codegen/query-specific-simd`: generated regions follow the same rule.

## Impact

`processor` (`Filter`, `NodeLabelFilter`, `SelectionEdits`) and `codegen`
(`GeneratedRegionState`). There is one new public processor class, so `support-matrix.json`,
`build-manifest.json`, the architecture map and the ownership metadata change. There is no planner,
binder or storage change, and no change to `FunctionRegistry.VERSION`.
