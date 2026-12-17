## 1. Group by node ID (C36, design D1)

- [x] 1.1 Upper bound: bi02, bi03, bi04 and ic04 rewritten by hand to group by IDs only, and with a Cypher `WITH` re-aggregation (AWS)
- [x] 1.2 Opt-in rule `AggregateKeysByNodeId` before `RemoveUnnecessaryJoinOptimizer`: ID grouping, key join, merge aggregates, primary-key path; binder factories for rebound aggregates and casts
- [x] 1.3 Result digests of every LDBC and LDBC-shaped matrix query equal with the rule off and on at 1 and 8 workers (AWS)
- [x] 1.4 Timed over the queries it fired on; narrowed to `STRING` keys not supplied by a primary-key lookup (AWS)
- [x] 1.5 Tests: rule unit tests over an in-memory graph (fires, primary-key path, left alone), opt-in list, client and Python rule lists; the logical-plan interpreter evaluates `SUM`, `MIN` and `MAX` so the benchmark-query differential covers the rule
- [x] 1.6 Narrowed rule re-timed off and on over the queries it fires on, on a host without other load (AWS)
- [x] 1.7 Draft 047 (statement-level rewrite before join order) listed in the roadmap backlog
- [x] 1.8 checkFormat, slowCheck, support matrix and build manifest (AWS; red only on the committed support matrix, which the rule's new entry changes)

## 2. Counting through CSR (C35, design D2)

- [x] 2.1 Probe LSQB q4, q7, q1 and star/chain variants: plans, and chain-runtime cost per hop (AWS)
- [x] 2.2 `RelTableScan.degrees` (list lengths only where no row is hidden) in the native and in-memory scans; native fixture test
- [x] 2.3 `COUNT_EXTEND_CHAIN` with from-node indices and optional hops; runtime tree count; mapper, explain description, interpreter
- [x] 2.4 Opt-in rule `CountExtendTrees` before `ForeignJoinPushDownOptimizer`, with one-relationship `OPTIONAL MATCH` leaves
- [x] 2.5 Tests: tree counts against enumeration (stars, inner nodes, optional leaves, deleted edges, multi-edges, declines), allocation budget, rule lists
- [x] 2.6 Timed off and on: q4, q7, a 3-hop star, q1 (AWS)
- [x] 2.7 Result digests of every LSQB, LDBC and LDBC-shaped query equal with the rule off and on at 1 and 8 workers, on the final build (AWS)
- [x] 2.8 q1 at 8 workers with the rule on (not fired): isolated re-run; a warm-up order effect, not the rule (design D2)

## 3. Remaining candidates

- [x] 3.1 C30: the processor's `COUNT_REL_TABLE` placeholder fails every one-hop keyless `count(*)`; no matrix shape needs it, so draft 048
- [x] 3.2 C40: small-domain aggregation without hashing needs a second aggregate-state layout with its kernel decision record; deferred to draft 049
- [x] 3.3 C5, C10, C11, C17, C37: no upper bound measured in 013-3; deferred with their evidence to draft 050
- [x] 3.4 checkFormat, slowCheck, support matrix and build manifest on the final tree (AWS host A; the known `DatabasePageCacheTest` flake failed once under the first run and passed alone and in the rerun)
