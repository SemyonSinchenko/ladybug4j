# Proposal: Price masked closing builds against intersections

Status: draft stub, from the maintainer's benchmark run of 2026-12-29 (ladybug4j 7ec36e8 against
86912b8b). Part of a batch of fixes that is measured together; not implemented.

## Why

The benchmark's `custom/cycles` queries (seeded by 100 Persons through `$personIds`) became
2-25x slower in all three modes between the two runs: SF1 c2 38 to 607 ms, c3 28 to 622 ms, c4
1084 to 4761 ms; SF0.1 c1 255 to 906 ms. SF1 c1 got 2x faster.

Laptop reproduction (SNB SF0.1, the benchmark's first seed list, one JVM, best of 10):

| Query | 7ec36e8 | 86912b8b | 86912b8b, `MaskedClosingBuilds` off |
|---|---|---|---|
| c1 (4-cycle) | 315 ms | 1220 ms | 317 ms |
| c2 (4-cycle with chord) | 117 ms | 251 ms | 79 ms |
| c3 (4-clique) | 192 ms | 289 ms | 55 ms |
| c4 (Person-Tag 4-cycle) | 135 ms | 187 ms | 98 ms |

A bisection over the planner commits (c2 plan with or without an `INTERSECT`) puts the change in
86912b8b. Switching off only `MaskedClosingBuilds` (change 428, on by default) restores every
query, so the credit of 428 is the cause. The decision of 428 says to re-open it when a credited
query gets slower.

Mechanism, as far as known:

- The credit applies only to two-key inner hash joins. An `INTERSECT`'s builds get the same
  probe-to-build masks (c2 before: `#18 INTERSECT ... sip=PROBE_TO_BUILD`, builds
  `maskedBy=[13]`, `[12]`), but keep native's full build cost. With a selective seed the closing
  hash joins look cheaper than the worst-case-optimal intersection, and the plan enumerates the
  open path `a-b-c-d`, accumulates it twice and closes it late.
- A prototype that credits each intersection build the same way (single key, same SIP
  conditions, share of the key's domain named by the probe) brought back c4's intersection
  (95 ms) but not c1-c3: they still choose the open-path-then-close plans. So the hash-join
  credit is also overstated for these shapes. The likely parts are the probe's flat key tuples
  (a factorized multi-hop probe), the accumulation and second materialization the closing plan
  adds, and masks that, after three hops from 100 seeds, name most of the Person domain; none of
  these is verified.

## What Changes (candidate)

- Credit masked intersection builds as hash-join closing builds are credited, so both closings
  are priced alike.
- Find why c1-c3 still pick the closing hash joins (estimates of `P`, the share and the
  accumulation against measured rows) and correct the credit, or restrict it to the shapes where
  it was measured to pay (bi17, bi18), with the rule's scope recorded.
- If no fair version keeps bi17/bi18 and the cycles, turn the rule off by default (opt-in), as
  the 428 decision allows.

## Gate

custom/cycles c1-c4 at SF0.1 and SF1 against the 7ec36e8 times and against the rule switched
off; bi17 and bi18 against 428's numbers; the corpus digests; LDBC, LSQB and the rest of
SNB/FinBench/custom with the rule on and off, on AWS, as part of the batch rerun.

## Capabilities

### Modified Capabilities
- `optimizer/rules` (`MaskedClosingBuilds`)

## Impact

`optimizer/.../NativeCostModel.java`, `MaskedClosingBuildsTest`, cycles plan tests.
