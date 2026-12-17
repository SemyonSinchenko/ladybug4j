# Design

## Context

013-3 starts from the aggregates of the LDBC-shaped set whose profiles spend 31-40 % on string payload gathers,
resets and string hashing (bi02, bi04; candidate C36), and from LSQB, where every query is a `count(*)` over joins
(C35). Scope of every number below unless stated: AWS c7i.4xlarge (host A, or host C where named), C1E/C6 off,
Temurin 25.0.4.1, LDBC SNB SF1, jshell over the bench jar of the tree after 013-2, warm JVM, 12 runs per query and JVM
of which the last 8 count, medians pooled over two interleaved JVM rounds, one session, no native cell; indicative only.

## Decisions

### D1. C36 kept as the opt-in rule `AggregateKeysByNodeId`

**Upper bound.** bi02, bi03, bi04 and ic04 were rewritten by hand to group by node IDs and return no names (the
rows differ; an upper bound only). Medians, original to ID-only, in ms: bi02 196 to 92 at 1 worker and 44 to 29 at 8;
bi04 3430 to 1400 and 736 to 200; ic04 88 to 33 and 39 to 17; bi03 21 to 18 and 20 to 13. The same rewrite in Cypher,
grouping by the node and its name in a `WITH` and aggregating again, was slower (bi02 1.12x, bi04 1.17x at 1 worker):
the name still flows through the joins, so Cypher cannot express the win.

**Rule.** Before `RemoveUnnecessaryJoinOptimizer`, an aggregate whose keys are properties of a single-table node
groups by the node's internal ID, joins the node table for the key properties once per group, and aggregates again
by the original keys with merge functions (counts and integer sums summed as 128-bit integers, minima and maxima
merged; counts cast back to `INT64` under their original names). When every replaced key is a primary key, the ID
makes the same groups and only the join is added. Projection pruning then drops the name from the scans and joins
below, and `RemoveUnnecessaryJoinOptimizer` removes a join that only fetched it. The rule is placed after join order:
the statement's join order is computed from its collected properties, so a rule cannot change it (draft 047).

**First version, every key type.** Result digests of all 48 LDBC and LDBC-shaped queries were equal with the rule
off and on at 1 and 8 workers. It fired on 10 queries; ratios on/off of the medians (1 worker | 8 workers):

| Query | Kept version fires | 1 worker | 8 workers |
|---|---|---|---|
| bi02 | yes | 0.56 | 0.75 |
| bi04 | yes | 0.66 | 0.68 |
| ic04 | yes | 0.31 | 0.55 |
| q19 | yes | 0.80 | 0.53 |
| q17 | no | 1.25 | 0.51 (noisy) |
| bi03 | no | 1.19 | 1.16 |
| bi05 | no | 0.88 | 0.86 |
| ic03 | no | 0.89 | 0.92 |
| ic07 | no | 1.38 | 1.48 |
| ic12 | no | 0.93 | 1.00 |

A fixed-width key costs about as much to carry and hash as an ID, so the extra join and second aggregate only add
work; a key that a primary-key lookup join fetches is not carried through joins below it either. Estimates did not
separate winners from losers (ic04's estimated input was 1 row), so a cardinality threshold was rejected.

**Kept version.** The rule replaces only `STRING` keys not supplied by a primary-key lookup join. It fires on q19,
bi02, bi04 and ic04, all winners above. Re-timed on host C with nothing else running (ratios on/off; bi03 and ic12,
where it does not fire, are the noise check):

| Query | 1 worker off / on ms | ratio | 8 workers off / on ms | ratio |
|---|---|---|---|---|
| q19 | 34.5 / 26.4 | 0.76 | 8.2 / 4.0 | 0.49 |
| bi02 | 164.9 / 94.4 | 0.57 | 35.3 / 35.5 | 1.00 |
| bi04 | 3238 / 2187 | 0.68 | 769 / 523 | 0.68 |
| ic04 | 79.1 / 30.8 | 0.39 | 32.2 / 18.8 | 0.58 |
| bi03 (not fired) | 15.4 / 15.6 | 1.02 | 6.7 / 5.8 | 0.86 |
| ic12 (not fired) | 178.4 / 175.4 | 0.98 | 162.2 / 159.9 | 0.99 |

The controls put the noise band at about 0.85-1.15 at 8 workers, so bi02's 8-worker result (0.75 in the first
version's run, 1.00 here) is within noise; every other cell is a win beyond it.

The rule stays opt-in: four queries of one suite and one scale do not make a default. bi04 keeps most of its gap to
the ID-only bound (2.19 s here against 1.40 s for the ID-only query on host A, 1 worker) because its join order is still the one chosen for name
payloads; draft 047 moves the rewrite before join order.

**Test oracle.** The logical-plan interpreter evaluated every aggregate as a count, so the benchmark-query
differential with every opt-in rule on failed on q17 and q19 (a `SUM` of partial counts was counted). It now evaluates
`SUM`, `MIN` and `MAX`; the rule's own tests run the physical engine.

### D2. C35 kept as the opt-in rule `CountExtendTrees`: stars counted from CSR list lengths

**Probe.** LSQB q4 counts a star around a message (tag, creator, likers, replies). Its plan is already factorized
(one message scan, four unflat extends, a count over their product), so it enumerates nothing, yet it took 254 ms at
1 worker against native's 102 ms (005 matrix). Draft 043 attributes most of it to CSR neighbour decode. The native
chain count (`COUNT_EXTEND_CHAIN`) only takes linear chains, and through its runtime two-hop chains over the same
tables cost 95-108 ms at 1 worker, about what the factorized extends cost: counting through the chain runtime alone
would not win. A hop into a leaf needs only degrees, and storage already reads degrees from CSR list lengths alone
for `COUNT_REL_TABLE` and planner statistics.

**Rule.** `CountExtendTrees`, placed before `ForeignJoinPushDownOptimizer` (just after the first
`CountRelTableOptimizer`, whose name appears twice in the sequence), takes a keyless `COUNT(*)` that native's chain
match declined because its extensions form a tree with a node of three or more extensions. It roots the tree at the
first node with the most extensions and orders hops breadth first. `COUNT_EXTEND_CHAIN` carries each hop's from-node
index (a chain keeps `0, 1, ..., n - 1` and its explain line), and the runtime multiplies per-offset products: a hop
into a leaf multiplies in degrees read by a new `RelTableScan.degrees` (list lengths only where no row is hidden), and
a hop into an inner node sums the target's product as the chain runtime does. Relationship isomorphism is not
enforced by non-recursive matches, so per-node products count exactly what enumeration counts.

**Optional leaves.** LSQB q7 is q4 with the likers and replies in two `OPTIONAL MATCH`es, planned as left joins on
the message whose build side is the inner join of the message's distinct correlated IDs with one extension. Such a
left join adds a row per match and keeps a row without one, so it contributes `max(degree, 1)` per message. The rule
accepts it when the optional match is exactly one filter-free extension ending at a leaf; `COUNT_EXTEND_CHAIN` marks
such hops optional (a chain has none), and the runtime raises their zero degrees to one.

**Measured** on host C (LSQB SF1, two interleaved JVM rounds, medians of the last 8 of 12 runs, rule off / on; the
second build, with optional leaves):

| Query | 1 worker ms | ratio | 8 workers ms | ratio |
|---|---|---|---|---|
| q4 (4-hop star) | 251 / 82 | 0.33 | 37.3 / 14.8 | 0.40 |
| 3-hop star (q4 without replies) | 154 / 59 | 0.38 | 22.5 / 11.6 | 0.52 |
| q7 (q4 with two optional leaves) | 9172 / 79 | 0.009 | 1631 / 14.1 | 0.009 |
| q1 (chain, not fired) | 220 / 223 | 1.01 | 36.3 / 53.8 | 1.48 (see below) |

The first build (without optional leaves) measured q4 at 0.31 / 0.35 and q1 at 1.04 / 0.99 in the same way. Against
native in the 005 matrix (another session, indicative only: q4 102 / 15 ms, q7 6558 / 1030 ms at 1 / 8 workers), q4
moves from 2.5 / 2.5 of native to 0.8 / 1.0, and q7 from 1.4 / 1.6 to about 0.012 / 0.014.

**Results.** On the final build, result digests of all 61 LSQB, LDBC and LDBC-shaped queries were equal with the rule
off and on at 1 and 8 workers (host C); the same three queries (`c-tag`, `s-bi01`, `s-ic13`) fail with the same
unsupported-feature error in both modes.

**q1 at 8 workers.** The rule does not fire on q1 (a chain), so its plan is the same in both modes. Re-run on host C,
three rounds, 16 runs per JVM at 8 workers, medians of the last 8: q1 alone took 52-55 ms with the rule off and 52-54 ms
on. Run after q4 and the 3-hop star in the same JVM, it took 37-40 ms with the rule off in two rounds and 54 ms in the
third, and 51-54 ms with the rule on in all three. The 1.48 above is therefore a warm-up order effect: the factorized
extends that q4 and the star run with the rule off sometimes leave q1's extend path faster, and that path is not
warmed when those queries are counted from degrees. q1's own speed does not change. A suite-level comparison of the
rule should run each query in its own JVM or interleave the order.

### D3. C30, C40, C5, C10, C11, C17 and C37 deferred to drafts

C30: the processor's `COUNT_REL_TABLE` is a placeholder (processor/relational-operators "Located physical contracts"),
so the default sequence fails a keyless one-hop `count(*)` over a property-free node scan, for example
`MATCH (:Tag)<-[:Message_hasTag_Tag]-(m:Message) RETURN count(*)` on LSQB SF1. No matrix query has this shape, so it is
left to draft 048, which can reuse `RelTableScan.degrees`. C40 needs a second aggregate-state layout with its own
kernel decision record and allocation tests (draft 049). C5, C10, C11, C17 and C37 have no upper bound yet, and each
needs an operator change rather than a rewrite over existing operators (draft 050). No measurement in this change
rejects any of them.
