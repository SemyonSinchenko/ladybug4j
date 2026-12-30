# Proposal: Mask correlated optional legs like native

Status: draft stub, from the review of the published benchmark run `aws-all8-main` (2026-12-29).
The cause is not found yet; not implemented; unplaced.

## Why

`snb-bi/bi5` (messages of one tag, their creators, `OPTIONAL MATCH` of likes and of replies per
message) is 6.4x native at SF1 in the published run (86.7 ms against 13.6 ms). Locally (LDBC-shaped
SF1, 12 workers, `Abbas_I_of_Persia`: 3,460 tagged messages) both optional legs scan all 3,055,774
messages and extend every like and every reply (pipelines 0 and 1: about 1.7 s of CPU), then join
the 3,460 correlated message keys:

    graph 1: plan 1 of 3, cost 6, HJ(message._ID){}{E()S(message)}
    HashJoinSIPOptimizer: HASH_JOIN[message._ID]: probe-to-build SIP declined, the probe side is not selective
    HashJoinSIPOptimizer: HASH_JOIN[message._ID]: SIP declined, correlated leg

The correlated keys (an expressions scan over the outer accumulate) are the probe, and a probe that
is only an expressions scan does not qualify for a probe-to-build mask (native's
`isProbeSideQualified`, ported as is). Pinned native `v0.22.1` (`lbug_cli`, `PROFILE`, same
database copy) plans the same leg the other way: the correlated keys are the build
(`HASH_JOIN_BUILD[39]`, 3,460 tuples) with a `SEMI_MASKER[38]` that masks the leg's
`SCAN_NODE_TABLE[31]` of messages, so the reply leg's build holds 2,790 rows. Both orientations
cost 6 under the correlated-domain cap of 1, and the two engines keep different ones; the
enumeration (`planInnerHashJoin`) and the retention (`SubgraphPlans::addPlan`) are ported
faithfully, so the difference lies in the estimates or in the order plans reach the table.

## What Changes (candidate)

1. Find why the orientation differs from pinned native (the candidate costs of both orientations,
   the order of `plans(subgraph)`, the cap of correlated domains of change 405) and match native's
   choice, or
2. independently of the tie: let the correlated keys of an optional leg mask the leg's scan of the
   correlated node whichever side they are on (the keys are exact and few), with the SIP decision
   reading their planning cardinality.

## Gate

LDBC-shaped SF1 bi5 and the other BI/IC queries with correlated optional legs (plan digests
first), 1 and 8 workers; no cell worse beyond noise.

## Capabilities

optimizer (join order tie or SIP over correlated legs); decided in the design.
