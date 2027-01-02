## ADDED Requirements

### Requirement: Canonical join-order ties
The built-in opt-in rule `CanonicalJoinOrderTies`, placed before `JoinOrder` and off by default, SHALL change no plan itself and SHALL make the join-order step break ties between plans of equal cost by an order that does not depend on the order the query writes its patterns in: fewer estimated rows summed over the plan's operators (the join-order cost model's cardinalities, saturating) first, then the lexicographically smaller join encoding. Subgraph retention SHALL replace a retained plan by an offered plan of the same factorization key and equal cost that the order puts first; the greedy pass of `GreedyJoinOrderBound` SHALL keep, among the subgraphs of a level whose retained plans cost the least, the one whose plan the order puts first; the final choice among a graph's complete plans of the lowest cost SHALL take the one the order puts first; and a hash-join candidate whose candidate cost equals the subgraph's maximum cost SHALL be offered (native offers it only below the maximum). Plans alike in both keys, the truncation of a full subgraph or level, and lookup-join gates SHALL keep native's behaviour. The join-order trace SHALL say that join order breaks cost ties by estimated rows, then join encoding. Rows SHALL be unchanged. The rule is selected through the engine option `optimizer.rules` (`CanonicalJoinOrderTies`), the Python `optimizer_rules` list and the session's switched-on rule names.

#### Scenario: Equal-cost plans are kept whatever the offer order
- **WHEN** two plans of one factorization key and equal cost and a dearer plan are offered to cost-based retention with a tie order, in two orders
- **THEN** the plan the tie order puts first is retained in both, and retention without a tie order reports none

#### Scenario: Reversed patterns join-order alike
- **WHEN** each LDBC benchmark query 1 to 30 with at least two comma-separated patterns in its first `MATCH` is optimized with the rule over the seeded test graph's statistics, as written and with those patterns reversed
- **THEN** both plans have the same join encoding for every such query, including q07, q18, q19, q24 and q28, which plan differently without the rule, and both return the same rows
