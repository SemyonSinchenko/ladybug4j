# Tasks

## 1. Constant divisors
- [x] 1.1 `ConstantDivisors.cannotFail` and `mayRaise` refinement (expression)
- [x] 1.2 `ConstantDivisorsTest` (expression), dense-`AND` lowering test in `ConstantDivisorStageTest` (codegen)

## 2. Constant lists
- [x] 2.1 `ConstantListMembership` limits and element types (function)
- [x] 2.2 Binder rewrite of short lists under the call's name (`ExpressionBinder`), `BinderScenarioTest` scenario
- [x] 2.3 Lowering of constant lists up to 16 elements (`StageIRBuilder`), `ConstantListStageTest`

## 3. End to end and measurement
- [x] 3.1 `ConstantMembershipQueryTest`, both modes
- [x] 3.2 Rows and timing of custom/boolean against HEAD (laptop smoke, design)
- [x] 3.3 Follow-up drafts 421 (C2 compile latency) and 422 (string CASE results)
- [x] 3.4 Gates: checkFormat, check, slowCheck
