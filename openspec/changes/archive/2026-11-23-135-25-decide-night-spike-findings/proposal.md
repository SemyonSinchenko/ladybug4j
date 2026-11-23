# Proposal

Depends on: 135-16-investigate-extend-kernel-binding-cost, 135-21-spike-fused-decode-in-extend,
135-22-spike-compile-cost-and-tiering and 135-23-spike-execution-vector-capacity (their measured findings).
Added by the maintainer on 2026-11-20, so that those four changes can be archived with their measurements
while the decisions they raise wait for one review with the maintainer, before change 144.

## Why

Changes 135.16 and 135.21-135.23 measure open questions of the code-generation thesis: the extend
predicate kernel and its per-window cost, decode fused into extend predicates, compile cost and tiering, and
the execution vector capacity. Each one ends in a decision that changes the roadmap (the kernels kept,
change 145.1's generated-kernel non-goal, the code-generation backend and trigger policy, change 136's scope,
the default capacity). The maintainer takes these decisions together, from the numbers, in this change.

## What Changes

The agent fills the table below as each change is archived; the maintainer decides each row, and this
change then records the decisions in `design.md` and the binding outcomes as spec deltas, or drafts the
follow-up changes they need.

| From | Question | Findings (design of the source change) | Recommendation | Decision |
|---|---|---|---|---|
| 135.16 | Extend predicate kernel kept or reverted (by its gate rule), with which cuts and predicate depths | Kept by the gate rule (135.16 design D5, D6): eager / interpreted temporal medium 0.822, typed extend 0.914 (`ed4`/`ed8` 0.75), fan-out 0.986, LDBC controls within the two-state fork noise, after a branch-free filter word in the emitter (the per-row branch, not frame binding, was the cost) | Keep for every owned stage; re-run the LDBC controls with four or more forks per cell || Accepted (2026-11-23): kept for every owned stage; the next LDBC control runs four or more forks per cell (design D1) |
| 135.16 | Does change 145.1 keep generated kernels as a non-goal | Its reason (change 135.2 D5) no longer holds: binding is at most 1.7 % of the extend, and generated predicates now win at depth 4+ and on `CASE` scores | Drop the non-goal; let 145.1's relation predicates use the same kernel path || Accepted (2026-11-23): non-goal dropped from change 145.1 (design D2) |
| 135.21 | Fused decode in extend predicates: L1, L2, for which codecs and predicate classes; a follow-up implementation change | L1 / eager: temporal medium 1.005, large 0.983 (one run), typed extend 1.035, fan-out 1.075; L2 / eager 1.008-1.294 (135.21 design D2); prototypes removed, AML cells a09/a10 kept | No follow-up now; revisit L1 only with whole-run word unpack shared across stages || Open for discussion: the spike did not cover the cells where fusion could pay; follow-up spike change 151.5 (design D3) |
| 135.22 | Code-generation backend (Janino or ClassFile API) | Janino 120-170 ms per region, ClassFile 13-20 ms; C2 50-140 ms either way; steady state equal (ClassFile / eager 0.98-1.01) (135.22 design D2) | Keep Janino now; ClassFile only if latency to first generated batch matters || Open for discussion: recommendation ClassFile for stages, a source compiler only with a UDF change of its own; follow-up change 151.1 (design D4) |
| 135.22 | Tiering trigger policy and its default | Measured interpreted time per region (200 ms) / interpreted: temporal 0.800, typed 0.983, LDBC SF1 1.088; the 10,000-batch constant: 0.800, 0.982, 1.245; break-even 25,000-100,000 batches | Replace the batch constant with measured time per region || Accepted (2026-11-23): measured interpreted time per region; follow-up change 151.2 (design D5) |
| 135.22 | Vector API flavors in compiled stages | JMH 0.651 of interpreted vs 0.868 scalar-generated; compare 0.66, nullable INT64 + 0.44; scalar-generated DOUBLE + 1.55 (vector 1.02); typed medium vector / eager 0.957 | Decision record for compare-to-bitmask and nullable INT64 + || Accepted (2026-11-23): compare-to-bitmask and nullable `INT64` `+` with a decision record; follow-up change 151.3 (design D6) |
| 135.22 | Does change 136 proceed as drafted | Each stage class costs 50-140 ms of C2; LDBC SF1 eager is 1.14 of interpreted | Proceed, with stages triggered by measured time, not eager compiles || Accepted (2026-11-23): proceeds as drafted, its stages triggered by measured time (change 151.2), not compiled eagerly for short queries (design D7) |
| 135.23 | Execution vector capacity: 2 048, another default, or per pipeline from exact plan facts | Against 2,048: LDBC SF1 1,024 0.857 / 16,384 1.71; SF0.1 0.935 / 1.80; typed 1.057 / 0.957; temporal 1.051 / 1.038; fan-out 0.978 / 0.947 (135.23 design D5). The parameter is kept (default 2,048); two scan requirements now say "at most the execution vector capacity (2,048 by default)" instead of 2,048 | Keep 2,048; a follow-up change for a per-pipeline capacity (1,024 for extend and lookup pipelines, 4,096-8,192 for fixed-width scan/filter/aggregate) || Accepted (2026-11-23): default stays 2,048; per-pipeline capacity in follow-up change 151.4 (design D8) |

The spike prototypes of changes 135.21 and 135.22 are reverted when those changes are archived; a kept
prototype is re-implemented by a follow-up change. Defaults stay unchanged until this change decides them.

## Non-goals

New measurements, except those a decision explicitly asks for.

## Capabilities

### Modified Capabilities
None: every decision is carried by a follow-up change (151.1-151.5) or by an edit of an existing draft
(145.1, 136); see design.md.

## Impact

`openspec/README.md` order table (follow-up changes), and the spec deltas of the decided rows.
