# Design: Price intersections against closing hash joins

## Scope taken

Part A item 2 only: masked intersection builds get the credit that masked closing hash-join builds
already get under `MaskedClosingBuilds`, so join order prices both closings of a cycle with their
masks. Part A item 3 (the SIP decision and the credit counting the probe's join keys, sc4), part B
(to-one builds out of intersections, LSQB q2) and part C (the intersection cost audit) moved to
draft 552: each needs its own gate, and B needs a new rule carried through `JoinOrderStep`.

## Mechanism

`c3` (the 4-clique over `knows`, seeded) shows the fault on the SNB SF0.1 dataset. With the credit
on, join order picks two two-key closing hash joins over an unmasked triangle build `b-d-c` from
every person. It estimates 2,814 rows for that triangle build, which yields 129,076. Without the
credit it picks two intersections from the seeds. The chosen plan's native cost is higher than the
intersection plan's (219,508 against 148,964), so the credit on one closing build (scan all persons
and their `knows` edges, about 86,000 with the penalty, almost all of it credited for six probe
keys) made it win. The intersection plan's five builds are scans and extensions of the same kind,
about 30,000 each, and masked probe-to-build in the final plan, but they were priced whole. The
credit was one-sided.

`NativeCostModel.intersectBuildCredit` mirrors `closingBuildCredit`:

- It applies only where the SIP optimizer would mask the builds: the probe, with its flattens
  removed, is not a recursive extend, reads no earlier part and passes
  `HashJoinSipOptimizer.probeQualified`. Also no build may be more than `SIP_RATIO` smaller than
  the probe, because `PlannerSipProhibitions` then sets `PROHIBIT_PROBE_TO_BUILD`.
- Each build that is flattens and extensions over a plain scan of a key node keeps the share
  `min(1, P_k / D_k)` of its cost.
- Intersection builds have no build penalty in native's cost, so none is credited.
- The accumulation is charged once, at the largest key-tuple count of the probe, which is the
  probe's flat tuples when one key is flat.

## Evidence

Laptop (12 cores), SNB SF0.1 from the dataset pin. Default workers, warm, one JVM per cell, eight
runs; the medians are of runs 4-8. The three cells are "new" (this change), "old" (the tree before,
the same build with the intersection credit switched off by a scratch switch that was removed
afterwards) and "off" (`MaskedClosingBuilds` switched off). The seeds are `a.ID % 15 = 0` (about
100 persons) instead of the benchmark's `$personIds` list.

The texts are reconstructions. The benchmark project's `custom/cycles` queries are not in this
repository, so the four cycle texts are written from the 432 proposal's descriptions, and "TAG_CYCLE"
is the unit test's shape. My c1 and c2 did not reproduce the proposal's regression in the old tree.

| Shape | new ms | old ms | off ms |
|---|---|---|---|
| c1 4-cycle over `knows` | 114 | 120 | 98 |
| c2 4-cycle with chord | 34 | 155 | 118 |
| c3 4-clique | 38 | 104 | 31 |
| c4 Person-Tag 4-cycle | 57 | 59 | 51 |
| TAG_CYCLE (`p.firstName = 'Jun'`) | 7.8 | 14.7 | 11.8 |
| Tag-post-forum-member-post-tag cycle | 24 | 38 | 18 |
| Tag-post-creator-member-forum-container cycle (bi17-like) | 5.6 | 24 | 4.9 |
| Person-knows-person plus common forum | 20 | 19 | 21 |
| Seeded `knows` triangle | 9.1 | 7.1 | 9.1 |

- Rows are equal in every cell.
- Plans are unchanged, new against old, on all nine LSQB queries (hf-lsqb-sf1), the 30 LDBC-style
  queries and the 21 SNB shape queries of the AWS query set (SNB SF0.1).
- So the proposal's q2/q3/q8/q30 gate does not apply to this part, and no AWS run was taken.

What would re-open it:

- The maintainer's gate on the benchmark project (custom/cycles c1-c4 at SF0.1 and SF1, bi17 and
  bi18 against 428's numbers) showing a loss against "old" or against `MaskedClosingBuilds` off.
- A plan change in the corpus digests.

## Open risk

The proposal records a prototype of the same credit that brought back c4's intersection on the
benchmark's real texts but not c1-c3. This implementation may differ from that prototype: it
charges the accumulation once, at the largest key-tuple count, and it checks the planner's
SIP-ratio prohibition. The prototype's code is not in the tree, so the difference is not known.
The reconstructed c2 and c3 recover here, but whether the real c1-c3 recover is known only after
the maintainer's gate. If they do not, the hash-join credit itself is overstated for them; the
proposal lists the likely parts (the probe's flat key tuples of a factorized multi-hop probe, the
accumulation and the second materialization, masks that name most of the domain), and draft 552
item 3 addresses the first.

## Not done

- The benchmark-project gate above. It is the maintainer's, because the corpus is not in this
  repository.
- No fair version of the credit was found to lose, so switching `MaskedClosingBuilds` off by
  default (the proposal's fallback) was not needed.
