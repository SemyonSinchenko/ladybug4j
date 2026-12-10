## 1. Parse and bind

- [x] 1.1 Parser: transform the four kinds, carry the `WSHORTEST` key, retire `RECURSIVE_RELATIONSHIP` and the pattern category; regenerate the parser corpus against the native oracle (D1)
- [x] 1.2 Binder: `RecursiveSearch`, weight and `_COST` on `RecursiveInfo`, acyclic semantic, lower-bound and weight-type errors, `cost(e)` (D1, D2)

## 2. Plan and run

- [x] 2.1 Planner: explain and schema of a shortest recursive extend; placeholder label (D5)
- [x] 2.2 Graph: first-visit parent recording, expansion mask, one path per destination (D3)
- [x] 2.3 Graph: `WeightedShortestSearch` with governed buffers and native weight errors (D4)
- [x] 2.4 Processor: mapper and `RecursiveExtend` for both searches, cost column, support texts (D3-D5)

## 3. Tests and gates

- [x] 3.1 Parser, binder, graph and query tests against the simple-path reference, errors, bounds, predicates, undirected, explain
- [x] 3.2 Regenerated support matrix, build manifest and goldens; `checkFormat`, `check` on AWS, `openspec validate`
