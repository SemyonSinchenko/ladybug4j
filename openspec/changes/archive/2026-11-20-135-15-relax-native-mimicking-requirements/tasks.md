# Tasks

## 1. Specs

- [x] 1.1 Spec deltas for every item of design D3.
- [x] 1.2 Maintainer review of D1-D3 (in particular the D2 safety rule and the `beyond-native` outcomes N1 and N2).

## 2. Evaluation semantics (D2)

- [x] 2.1 Row reference evaluator: three-valued `AND`/`OR` short-circuit; fallible operations only at rows whose operand is needed.
- [x] 2.2 Interpreted kernels: the right operand of `AND`/`OR` over a narrowed selection when it is fallible, dense otherwise; the allocation budget holds.
- [x] 2.3 Emitter and fused stages: the same rule; the deferred-error protocol reports the row reference's error.
- [x] 2.4 Differential tests over interpreted, eager, adaptive and the row reference: false or null left operands with failing right operands, nested `AND`/`OR`/`CASE`, every selection form; the rewritten first-error tests of design D5.
- [x] 2.5 Replace `PhysicalMapper.errorFree` with the D2.3 placement rule for node scans (owned error-free predicates, sampling as policy; a conjunct that may raise only with its application-order predecessors, evaluated after them); extends keep today's eligibility until change 135.16.
- [x] 2.6 Filter pushdown orders only the conjuncts D2.3 leaves free (`FilterPushDownOptimizer.reapply`); one shared error-free test in the planner; tests for the three scenarios of "Only error-free conjuncts move".

## 3. Native defects

- [x] 3.1 Simple `CASE` with a null `WHEN` value matches nothing; corpus entry `case-null-when-simple` set to `beyond-native`, with a new `native-failure` value for native defects in `tools/generate-binder-fixtures.py`; fixtures regenerated.
- [x] 3.2 Floating `MIN`/`MAX` in the `Float.compare`/`Double.compare` total order with a canonical NaN result; worker- and order-independent tests. The total order makes a branch-free batch extreme legal for floats too (change 135.14 kept floats out because the native NaN rule is not transitive); measure it.
- [x] 3.3 Join-order retention past 16 keys replaces a kept key's plan with a strictly cheaper one.

## 4. Other rewrites

- [x] 4.1 `StateOwnership` statement-retained class; ownership metadata of the change 135.9 state.
- [x] 4.2 `adaptive` in the engine-option lists (Java and Python); the Python default follows the engine default.
- [x] 4.3 Rewrite the tests that pinned removed or relaxed requirements (design D5); keep the default-behaviour goldens.

## 5. Finish

- [x] 5.1 `checkFormat`, `check`, `git diff --check`; regenerate `support-matrix.json` and `build-manifest.json`; archive with every delta synced.
