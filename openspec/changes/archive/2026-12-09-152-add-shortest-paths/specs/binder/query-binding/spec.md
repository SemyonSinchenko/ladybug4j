## ADDED Requirements

### Requirement: Shortest-path kinds bind
A shortest-path relationship SHALL bind as a recursive relationship of its search kind, with the acyclic semantic native maps every shortest kind to, and native's bound defaults, maximum depth and relationship-table, comprehension and predicate rules. Its lower bound SHALL be 1: otherwise `SHORTEST` and `ALL SHORTEST` fail with native's `Binder exception: Lower bound of shortest/all_shortest path must be 1.`, and the weighted kinds, whose lower bound native ignores, fail with `Binder exception: Lower bound of weighted shortest path must be 1.` A weighted kind SHALL bind its weight as a property of the intermediate relationship, which SHALL have an integer, `FLOAT` or `DOUBLE` type, as native `checkWeightedShortestPathSupportedType`; any other type fails with `Binder exception: <type> weight type is not supported for weighted shortest path.` A weighted kind SHALL also bind a virtual `DOUBLE` cost, which `cost(e)` returns; `cost` over any other recursive relationship keeps failing with `Binder exception: Cost function is not defined for <e>`.

#### Scenario: Lower bound
- **WHEN** `-[e* SHORTEST 2..3]->`, `-[e* ALL SHORTEST 0..3]->` and `-[e* WSHORTEST(w) 2..3]->` are bound
- **THEN** the first two fail with native's shortest lower-bound message and the third with the weighted one

#### Scenario: Weight type
- **WHEN** `-[e* WSHORTEST(name) 1..3]->` is bound over a `STRING` property `name`
- **THEN** it fails with `Binder exception: STRING weight type is not supported for weighted shortest path.`

#### Scenario: Cost
- **WHEN** `RETURN cost(e)` is bound for `-[e* WSHORTEST(w)]->` and for `-[e* SHORTEST 1..3]->`
- **THEN** the first returns the `DOUBLE` cost of the weighted path and the second fails with `Binder exception: Cost function is not defined for e`
