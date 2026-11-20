# Tasks

## 1. Specs

- [x] 1.1 Spec deltas for every item of design D3.
- [ ] 1.2 Maintainer review of D1-D3 (in particular the D2 safety rule and the `beyond-native` outcomes N1 and N2).

## 2. Evaluation semantics (D2)

- [ ] 2.1 Row reference evaluator: three-valued `AND`/`OR` short-circuit; fallible operations only at rows whose operand is needed.
- [ ] 2.2 Interpreted kernels: the right operand of `AND`/`OR` over a narrowed selection when it is fallible, dense otherwise; the allocation budget holds.
- [ ] 2.3 Emitter and fused stages: the same rule; the deferred-error protocol reports the row reference's error.
- [ ] 2.4 Differential tests over interpreted, eager, adaptive and the row reference: false or null left operands with failing right operands, nested `AND`/`OR`/`CASE`, every selection form; the rewritten first-error tests of design D5.
- [ ] 2.5 Replace `PhysicalMapper.errorFree` with the D2.3 placement rule for node scans (owned error-free predicates, sampling as policy); extends keep today's eligibility until change 135.16.

## 3. Native defects

- [ ] 3.1 Simple `CASE` with a null `WHEN` value matches nothing; corpus entry `case-null-when-simple` set to `beyond-native`, with a new `native-failure` value for native defects in `tools/generate-binder-fixtures.py`; fixtures regenerated.
- [ ] 3.2 Floating `MIN`/`MAX` in the `Float.compare`/`Double.compare` total order with a canonical NaN result; worker- and order-independent tests. The total order makes a branch-free batch extreme legal for floats too (change 135.14 kept floats out because the native NaN rule is not transitive); measure it.
- [ ] 3.3 Join-order retention past 16 keys replaces a kept key's plan with a strictly cheaper one.

## 4. Other rewrites

- [ ] 4.1 `StateOwnership` statement-retained class; ownership metadata of the change 135.9 state.
- [ ] 4.2 `adaptive` in the engine-option lists (Java and Python); the Python default follows the engine default.
- [ ] 4.3 Rewrite the tests that pinned removed or relaxed requirements (design D5); keep the default-behaviour goldens.

## 5. Finish

- [ ] 5.1 `checkFormat`, `check`, `git diff --check`; regenerate `support-matrix.json` and `build-manifest.json`; archive with every delta synced.
