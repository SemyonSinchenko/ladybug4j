## ADDED Requirements

### Requirement: Limit pushdown into recursive extend
When a literal limit sits above an inner hash join whose probe side is a recursive extend, the optimizer SHALL record skip plus limit on the recursive extend, as native `LimitPushDownOptimizer` does. It SHALL do so only when every source the recursive extend runs from matches exactly one build row: the join's build side masks the extend's input node through build-to-probe SIP, or the join was removed. The limit operator SHALL remain.

#### Scenario: Limit reaches the recursive extend
- **WHEN** `MATCH (a:Person)-[:knows*1..3]->(b:Person) WHERE a.ID = 1 RETURN b.ID LIMIT 5` is optimized
- **THEN** the recursive extend carries limit 5, the `LIMIT 5` operator remains, and the result has 5 rows that the reference interpreter accepts

#### Scenario: Unsafe join keeps the limit above
- **WHEN** the same query is optimized with SIP prohibited for that join
- **THEN** the recursive extend carries no limit and the trace states why

### Requirement: Recursive extends in rewrites
Filter pushdown SHALL treat a recursive extend as a barrier, as native does. The direct relationship count, existence and intersection rewrites MUST NOT apply to a recursive extend. Probe-to-build SIP MUST NOT be chosen for a join whose probe side contains a recursive extend; the optimizer trace SHALL record this divergence from native, which results do not observe.

#### Scenario: Count over a recursive pattern
- **WHEN** `MATCH (a:Person)-[:knows*1..2]->(b:Person) RETURN count(*)` is optimized
- **THEN** no `COUNT_REL_TABLE` is created and the interpreter returns the reference count

#### Scenario: Probe-to-build is not chosen
- **WHEN** a recursive pattern's join qualifies for native probe-to-build SIP and not for build-to-probe SIP
- **THEN** no accumulate is added, the trace names the divergence, and results equal the reference

### Requirement: Recursive semi-mask targets
Before plain node scans and extensions, as native `tryApplySemiMask` does, the optimizer SHALL target recursive extends whose bound node is the key node as `RECURSIVE_EXTEND_INPUT_NODE`, and otherwise recursive extends whose neighbour is the key node as `RECURSIVE_EXTEND_OUTPUT_NODE`, in the opposite subtree of the owning join.

#### Scenario: Recursive input node is masked
- **WHEN** `MATCH (a:Person)-[:knows*1..2]->(b:Person) WHERE a.ID = 1 RETURN b.ID` is optimized with fixture statistics
- **THEN** the join's build side has a semi masker keyed on `a._ID` with target type `RECURSIVE_EXTEND_INPUT_NODE`, and the recursive extend runs one source

#### Scenario: Recursive output node is masked
- **WHEN** a recursive extend's neighbour node is the key of a hash join whose other side filters that node
- **THEN** the semi masker has target type `RECURSIVE_EXTEND_OUTPUT_NODE`, and the recursive extend emits only rows whose neighbour passes the mask
