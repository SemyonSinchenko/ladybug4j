# Tasks

## 1. Aggregate state steps as definitions (design D3)

- [x] 1.1 Record interpreted baselines before any edit: `GroupedAggregateBenchmark` and `OneEntryMinMaxBenchmark` at the smoke preset with the GC profiler, kept in `.agents-memory/136/`; verify the files exist.
- [x] 1.2 Add `function.kernel.AggregateDefinitions` (count steps, signed and unsigned integer sum steps over widened values word-split into the 128-bit state, the floating sum step, `INT128`/`UINT128` sum steps) with the checked shape and error sink, covered by the body fingerprint; verify `KernelDescriptorsTest` and the body-extraction test list every step (kernel-emitter "Aggregate state steps are kernel definitions", scenario "Step bodies are extracted").
- [x] 1.3 Make every interpreted count and sum loop (`sum*sInArea`, `sumAll`, `sumFloating`, `countStarsInArea`, `countValidInArea`, `CountInputs`) call the step definitions; verify `AggregateFunctionTest`, the grouped-update and overflow-order tests, `HotLoopJitTest` and the allocation tests pass unchanged, and add the test that no other method adds into a sum state ("Both paths call the step", "Overflow through the error sink").
- [x] 1.4 Re-run the 1.1 JMH cases; verify no case is more than 5 % slower, or fix before continuing. (AWS host C, four runs, numbers in design D3: `SUM` at parity after the overflow-test form; `COUNT_STAR` geomean 1.07 within a measured ±13 % noise between identical-code cases; accepted by the maintainer on 2026-12-04.)

## 2. Processor seams and the operator frame (design D1, D6)

- [x] 2.1 Add the processor seams `OperatorStage` (with its per-worker `Factory`), `KeyHashStage` (shared by the aggregate, distinct, build and unflat-key probe hashing) and `OperatorStageBinding`, bound by operator id in `StageBindings.operatorStages`; the aggregate sink, the build and the unflat-key probe call a bound `KeyHashStage` and keep their own code otherwise. The update and top-k phase interfaces are added with their generated implementations (groups 4 and 6). Verify all processor tests pass with no stage bound, the contract entries and ownership rows exist, and `OperatorStageTap` is in `HotMethodSizeArchitectureTest`.
- [x] 2.2 Add the per-operator measured time (one clock pair per batch around the sink's consume; probe work minus its input pull) with worker-local accumulation and per-morsel flush, and morsel-boundary adoption of a published stage into the same worker state; verify with a fake stage and a test clock (query-specific-simd modified "Adaptive compile trigger by measured time", scenario "Operator stage measures only its own work"; "Switch at a morsel boundary").
- [x] 2.3 Add `codegen.runtime.OperatorFrame` and `CompiledOperatorStage` (admitted in the constant pool as the operator stage ABI), the frame fill once per batch from the operator's views, `OperatorStageIR` with its canonical text and cache key under the operator emitter's own version (`OperatorStageEmitter.VERSION` 1), `FallbackReason.UNSUPPORTED_SCHEMA`, and the operators' prepare-time schema `processor.KeyHashSchema`; verify the "schema and kind separate cache keys" case of `OperatorKeyHashStageTest`, and that the allowlist admits no processor, storage or vector type.

## 3. Hash, distinct and build stages (design D1, D2)

- [x] 3.1 Emit phase 1 for grouping and distinct: fused per-row hash of every scalar key schema via `HashDefinitions` and combine, and the probe key words where the word path applies, flavoured per batch by key nulls, flatness and selection form; verify the seeded hash-equivalence test per schema (hash-table "Hash equivalence per schema") and "Generated stage reuses the table".
- [x] 3.2 Bind the aggregate and distinct sinks to their stage for keys-only schemas, including the per-`DISTINCT`-aggregate tables and the distinct limit cap; verify "Grouping and distinct equivalence" and "Limit cap generated" in eager and interpreted mode with 1 and 4 workers and directory resets.
- [x] 3.3 Emit and bind the hash-join build hash phase and the probe hash phase for one to three internal-ID keys, flat and unflat, both table variants chosen per batch; verify id-hash-join "Every join mode and variant" and "Variant chosen per batch from the table", and the probe allocation budgets run generated.

## 4. Aggregate update stages (design D4)

- [x] 4.1 Emit phase 2 for grouped aggregates: one loop per state area with every aggregate of the operator, `MIN`/`MAX` through the comparison definitions, `STRING` `MIN`/`MAX` winners handed to the shared string store, overflows recorded in area order; verify "Every function against the interpreted state", "Floating sum order" and "Overflow order".
- [x] 4.2 Emit the one-entry flavours for the simple aggregate and identity groupings, including the branch-free no-null `MIN`/`MAX` flavour; verify state equality against `updateAll` over every type and selection form, and the at-most-two-flavours rule.
- [x] 4.3 Multiplicity: fold the multiplicity per batch for `COUNT_STAR`, `COUNT`, `SUM` and `AVG`, ignore it for `MIN`, `MAX` and `DISTINCT`; verify "Factorized count and sum generated" records no copied or flattened rows.
- [x] 4.4 Split oversized update methods per aggregate group and fall back with `BYTECODE_BUDGET` past the split; verify with a 40-aggregate query that the stage splits and results equal interpreted, and with a forced small budget that it falls back.

## 5. Fused arguments (design D5)

- [x] 5.1 Detect the expression region feeding an aggregate and its argument-only columns; lower region plus aggregate into one stage IR, one class, one binding and one adaptive state; verify "Argument is not materialized" (no write to the argument vectors) and "Shared column stays materialized".
- [x] 5.2 Error order: deferred argument errors outrank overflows of the same batch; verify "Argument error outranks an overflow" and that a fused unsupported node makes the unit interpreted with the reason on both report lines.

## 6. Top-k stage (design D1, D2)

- [x] 6.1 Emit the top-k phase: leading-key pre-filter where it applies, then encode of every key of the kept rows into the run in one pass, through `OrderKeyDefinitions`; full sorts get no stage. Verify order-by "Records equal the interpreted encoding", "Top-k window generated" and query-specific-simd "Full sort keeps its interpreted path".

## 7. Verification, report, profile, allocation (design D7, D8, D9)

- [x] 7.1 Verification mode, per batch at the stage boundary (maintainer decision 2026-12-04, design D7): key hashes, top-k pre-filter and records, and the aggregate update from a restored state against the interpreted path; `Fault.WRONG_OPERATOR_RESULT` per stage kind; verify "Injected wrong aggregate result" and "Clean verification run" (`OperatorStageVerificationTest`, and every `PipelineFixture` plan in verification mode).
- [x] 7.2 Report lines (`AGGREGATE`, `DISTINCT`, `BUILD`, `PROBE`, `TOPK`) and profile counters under the operator id; verify "Each operator gets a stage", "Generated rows counted" with 1 and 4 workers, and "Unsupported schema falls back".
- [x] 7.3 Allocation-budget tests run generated for the aggregate, distinct, build, probe and top-k sinks (JUnit tag `allocation`, shared `AllocationBudget` helper, interpreted shell budgets); verify "Sink and probe budgets" and "Borrow only" (leases and scopes at baseline after success, error and cancellation).
- [x] 7.4 Add `CodegenContracts` entries and architecture-map rows for the operator stages; verify `ContractCoverage` and the architecture tests pass, and the kernel-emitter "No copied bodies" constant-pool test.

## 8. Gate (design D10)

- [x] 8.1 Add `benchmark/harness/remote/gate136.sh` and the JMH cases per operator family; run a local smoke of one query per family in each mode and verify checksums match.
- [x] 8.2 Run the AWS gate on hosts A-C; record the per-family and per-scale ratios, slopes, checksum status and the merge share in design.md under "Gate results"; apply the D10 rules, and stop and escalate to the maintainer if adaptive regresses or a family loses.
- [x] 8.3 Per the maintainer's D10 decision (2026-12-08): make the top-k stage opt-in through the built-in optimizer rule `GeneratedTopK` (logical order-by mark, `generatedStage` on the sink's explain line, stage built only for marked sinks); tests: `OptimizerRulesTest.theGeneratedTopKRuleMarksTheTopKOrderBy`, `TopKStageQueriesTest.theTopKStageNeedsTheOptInRule`, and the top-k stage tests run with the rule.

## 9. Integration

- [ ] 9.1 `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 900s ./gradlew check --no-daemon --continue`, `git diff --check`; regenerate `support-matrix.json` and `build-manifest.json`; verify `git status --porcelain` lists nothing of the change untracked and `openspec validate 136-generate-hash-and-aggregate-stages --strict` passes.

## Workflow follow-up

- The maintainer accepts the gate outcome (and confirms D2's merge exclusion).
- Archive the change and sync the six spec deltas.
