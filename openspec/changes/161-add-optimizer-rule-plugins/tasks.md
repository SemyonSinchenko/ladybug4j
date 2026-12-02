# Tasks

## 1. Rule interface and built-in registry

- [ ] 1.1 Add the public `OptimizerRule`, `RuleContext` and `Placement` types and the internal `RulePass` adapter (D1); verify the existing optimizer tests (`OptimizerPipelineTest`, `RewritePassesTest`) pass unchanged
- [ ] 1.2 Add the built-in opt-in registry and the configured sequence with anchors (D2); verify that the default sequence still matches the optimizer fixture manifest, and the "Opt-in rules are listed" and "A configured sequence keeps the default order" scenarios
- [ ] 1.3 Add an architecture test that `RuleContext` exposes no storage, memory, governor or execution type; verify that it fails on a deliberately added storage accessor

## 2. Configuration

- [ ] 2.1 `DatabaseOptions.optimizerRules` with opt-in names and user rules, validated at open (D3); verify the "Unknown anchor", "Opt-in by name" and "A rule name clashes" scenarios
- [ ] 2.2 Add the rule-set identity to the plan cache key; verify the "Different rule sets do not share plans" scenario
- [ ] 2.3 Isolate rule failures (D4); verify the "Throwing user rule" scenario
- [ ] 2.4 List every rule in the trace with its origin, and every built-in opt-in rule in the support output; verify the "User rule in the trace" and "Two rules at one anchor" scenarios

## 3. Ordered steps as a rule

- [ ] 3.1 Add the opt-in rule `TimeRespectingOrderedSteps`, the `orderedSteps` mark and its mapping, and remove `TimeRespectingSettings.orderedSteps` with its engine option (D5); verify the ordered-step tests of `TimeRespectingPathsTest` with the rule in place of the switch, and the modified "Ordered steps" scenarios
- [ ] 3.2 Add the benchmark engine option `optimizer.rules`, and switch `gate150-1.sh` and `gate150-1b.sh` to it; verify `RunnerArgumentsTest` and both scripts' `--dry-run`
- [ ] 3.3 Run the 30 benchmark queries and the time-respecting differential with every opt-in built-in rule on; verify the "Opt-in built-in rules preserve results" scenario

## 4. Python

- [ ] 4.1 `Database(..., optimizer_rules=[...])` through the bridge, with validation (D6); verify the "Opt-in optimizer rules" scenario in the Python tests

## 5. Completion

- [ ] 5.1 Regenerate `support-matrix.json` and `build-manifest.json` in that order; verify their check tasks pass
- [ ] 5.2 Run `timeout 600s ./gradlew checkFormat --no-daemon` and `timeout 900s ./gradlew check --no-daemon`; verify they pass, apart from failures already present at HEAD, which are named in the report
