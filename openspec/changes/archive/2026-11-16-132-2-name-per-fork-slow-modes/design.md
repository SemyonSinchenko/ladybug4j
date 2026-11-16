# Design

## Context

Change 132 F4 (deoptimization counts per fork do not explain the spread) and the gate data of
changes 131.1 and 132 in their designs.

## Decisions

### D1. Name the cause before fixing

The first deliverable is the named cause with the evidence of one slow and one fast fork; a fix
lands only with a before/after per-fork spread on AWS.

### D2. Gate

LDBC SF0.1 at one worker, four forks, the 132 tree against this change: the per-fork median spread
of the bimodal queries shrinks, and nothing is slower beyond the noise rule.

## Findings (2026-11-16)

### F1. The spread is between JVMs, not within one

Per-fork series of the 132.1 gate (LDBC SF0.1, one worker, two forks per round): each fork's
measured median equals the median of its last ten warm-up executions, so no fork is still warming
when measurement starts, and forks of one build land in different steady states: q19 7-8 ms against
19-22 ms, q17 2.4-7 ms against 14-20 ms, q11 11-14 ms against 26-38 ms. The measured windows of a
slow and a fast fork show no GC, no safepoint and similar context switches.

### F2. The cause: one encoder failed C1 in every sorting fork

The runner's JIT facts list exactly one engine compile failure in those forks, in every fork of q11,
q17 and q19 (all three sort): `FixedWidthValues::encodeOrderKeys`, "out of virtual registers in
linear scan". It is the failure class of change 124.11: a method C1's profiling tier cannot compile
reaches C2 only when the tiered policy happens to get there, so a random share of JVMs keeps the
encoder, and the sort loops that call it, in slow code. The single method held the order-key loops
of every width (eleven loops of segment accesses).

## Fix

`encodeOrderKeys` dispatches to one method per width (`encodeLongKeys`, `encodeIntKeys`,
`encodeShortKeys`, `encodeByteKeys`, `encodeInt128Keys`) with the same loops. Guard:
`OrderKeyJitTest` runs `OrderKeyJitGuard` in a child JVM with `-XX:TieredStopAtLevel=3` and fails on
any compilation failure of a `FixedWidthValues` method; against the unsplit method it reports
`FixedWidthValues::encodeOrderKeys out of virtual registers in LIR generator`, with the split it
reports none. The runner result now lists each fork's warm median (`forkMedianNanos`), in the Java
runner and the native runner alike.

## Gate (D2) and what stays open

AWS c7i, LDBC SF0.1, the 132 tree against this change, rows equal everywhere. One worker, two
forks, two rounds: 1.044 on medians (drift 0.879 base, 0.924 head), 1.013 on minimums. Four workers:
1.030 on medians, 0.998 on minimums. The sorting queries with four forks in two rounds, per-fork
medians in ms:

| Query | 132 tree | This change |
|---|---|---|
| q11 | 15.5-49.6 (spread 3.2) | 12.4-47.8 (3.9) |
| q17 | 5.8-7.2 (1.2) | 3.2-13.6 (4.3) |
| q19 | 9.7-27.8, 3 of 8 slow (2.9) | 7.6-21.1, 1 of 8 slow (2.8) |

The fix removes the compile failure (23 failed compilations of `encodeOrderKeys` over the base's
forks, none with this change) but not the slow modes: D2's shrinking spread is not met, and F2 is
not the whole cause. What remains correlated with a slow fork in these runs: `Column::copyRanges`
recompiled 6 to 9 times (several fast forks never list it among their most recompiled methods) and
slightly fewer deoptimizations. The change is kept for its compile fix (neutral in time) and its
per-fork medians; naming the rest needs a compilation log per fork (`-XX:+PrintCompilation`,
inlining of `copyRanges` and its callers) and is left open for the maintainer to schedule.
