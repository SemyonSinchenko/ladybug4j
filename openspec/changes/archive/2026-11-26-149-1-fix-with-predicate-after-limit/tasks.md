# Tasks

- [x] 1.1 Spec delta for `planner/logical-query` (the "Projection-body predicate" scenario, plus a scenario for the `SKIP` and `LIMIT` placement and its semantics); `timeout 120s openspec validate 149-1-fix-with-predicate-after-limit --strict`.
- [x] 1.2 `PlanValidator.requirePredicatesAboveProjections`: accept the projection body's last operator (the `PROJECTION`, or the `LIMIT` over the `MULTIPLICITY_REDUCER`) below any `FLATTEN`; a negative test with a predicate below the `LIMIT`.
- [x] 1.3 Audit the rewrite passes (filter push-down, group-key predicate push-down, limit push-down, top-k) for moves across the `LIMIT`; pin the result with an optimized-plan test.
- [x] 2.1 End-to-end tests with hand-checked values for the shapes in the proposal, with and without optimization, in every code-generation mode, with 1 and 4 workers; add the change 149 query to `TemporalAdjacencyPlanTest`.
- [x] 3.1 `git diff --check`, `timeout 600s ./gradlew checkFormat --no-daemon`, `timeout 2700s ./gradlew check --no-daemon`; archive and sync the delta.
