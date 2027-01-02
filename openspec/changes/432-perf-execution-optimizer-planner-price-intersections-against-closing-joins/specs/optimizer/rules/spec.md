## MODIFIED Requirements

### Requirement: Masked closing builds rule
The built-in rule `MaskedClosingBuilds`, on by default and switched off by name, placed before `JoinOrder`, SHALL change no plan itself and SHALL make the join-order step's native costs, and the hash-join candidate gate, count the build of a qualifying join at its masked share. A join qualifies when it is an inner hash join on two node keys without SIP yet, its build is flattens and extensions over a plain scan of one key node, its probe is not a recursive extend, holds no expressions scan of an earlier query part and is selective as the SIP optimizer's probe-to-build rule requires, and the SIP optimizer's direction test picks probe-to-build (the probe cardinality is below the build's and not above it by the SIP ratio). Its cost SHALL subtract `max(0, (1 - s) * (C + 2 * B) - P)`, where `C` is the build's cost, `B` its flat key tuples, `P` the probe's flat key tuples and `s = min(1, P / D)` with `D` the domain of the scanned key node. An intersection qualifies alike when its probe, with its flattens removed, is not a recursive extend, holds no expressions scan of an earlier query part and is selective as above, and no build's cardinality is below its probe's by more than the SIP ratio (the planner then prohibits probe-to-build masks); its cost SHALL subtract `max(0, Σ (1 - s_k) * C_k - max_k P_k)` over the builds that are flattens and extensions over a plain scan of a key node `k`, where `C_k` is that build's cost, `P_k` the probe's flat tuples of key `k` and `s_k = min(1, P_k / D_k)` with `D_k` the domain of `k`; intersection builds carry no build penalty. Every other cost, the cardinalities, and the estimates attached to the final plan SHALL stay native's; `BatchAndByteJoinCost` and `SemiMaskedJoinCost` SHALL take precedence when switched on. The rule is selected through the engine option `optimizer.rules`, the Python `optimizer_rules` and `disabled_optimizer_rules` lists and the session's rule names.

#### Scenario: Hand-checked credit
- **WHEN** the closing join of `MATCH (t:Tag)<-[:hasInterest]-(p:Person)-[:knows]->(q:Person)-[:hasInterest]->(t) WHERE p.firstName = "Ann" RETURN count(*)` probed by the filtered `p` side, with the build scanning the 1,000 persons `q` (cost 3,000, 2,000 key tuples) or the 300 tags `t` (cost 2,300), is costed with fixed statistics and a probe of 250 key tuples
- **THEN** native's cost 7,476 drops by `0.75 * 7,000 - 250` for the person build and by `(1/6) * 6,300 - 250` for the tag build, and the gate's credit equals the joined plan's credit

#### Scenario: Hand-checked intersection credit
- **WHEN** the intersection `I(q._ID){E(t)Filter()S(p)}{E(q)S(p)}{E(q)S(t)}` of the tag cycle above, whose filtered probe names 25 of the 1,000 persons and 50 of the 300 tags and whose builds cost 6,000 (from the persons) and 2,300 (from the tags), is costed with fixed statistics
- **THEN** native's cost 8,425 drops by `0.975 * 6,000 + (5/6) * 2,300 - 50`

#### Scenario: A probe reading an earlier part keeps native's plan
- **WHEN** `MATCH (p:Person)-[:knows]->(q:Person) WHERE p.firstName = "Ann" OPTIONAL MATCH (p)<-[:commentHasCreator]-(c:Comment)-[:replyOfPost]->(m:Post)-[:postHasCreator]->(q) RETURN count(*)` is optimized with fixed statistics with the rule on and off
- **THEN** the plan reads the first part through an expressions scan and both plans are equal

#### Scenario: One-key joins keep native's costs
- **WHEN** every enumerated plan of a filtered person-knows-person-interest-tag path is costed with and without the credit
- **THEN** every cost is equal

#### Scenario: The rule moves the selective side to the probe
- **WHEN** the tag cycle above is optimized with fixed statistics with the rule on and off
- **THEN** the plan without the rule is `HJ(p._ID,t._ID){E(p)S(t)}{E(t)E(q)Filter()S(p)}`, the rule's plan is the intersection `I(q._ID){E(t)Filter()S(p)}{E(q)S(p)}{E(q)S(t)}` from the filtered side, and the rule's trace says join order counts probe-masked closing builds at their masked share

#### Scenario: Same rows with and without the rule
- **WHEN** a tag cycle, a filtered tag cycle and a filtered knows triangle run over an in-memory graph with the rule on and off
- **THEN** the rows are equal and not empty
