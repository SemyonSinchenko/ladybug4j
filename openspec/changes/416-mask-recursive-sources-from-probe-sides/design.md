# Design: Mask recursive sources from probe sides

## Context

ic3 (SNB SF0.1, `personId` 910): the outer `HASH_JOIN[person._ID]` has the filtered one-row
`person` on its probe side and takes probe-to-build SIP. Its build side holds
`RECURSIVE_EXTEND[person-[:KNOWS*1..2]-friend]`, a leaf whose sources are every `Person` unless
an input mask restricts them. The planner had joined that extend with a bare `person` scan. The
join relayed the outer mask (scan masked, then build-to-probe to the extend's input), and
`RemoveUnnecessaryJoinOptimizer` removed it, as native does.

## Decisions

### Fix probe-to-build targets, not the join removal

The first prototype kept the relay join in `RemoveUnnecessaryJoinOptimizer`. It kept it when
another hash join on the same node existed, and a step after `HashJoinSIPOptimizer` dropped it
again when no masker reached its scan. It gave ic3 135-156 ms, against 840-945 ms for HEAD under
a concurrent gate run. But the kept join changed the estimates the SIP pass saw: on is2 the
`post._ID` join lost the build-to-probe output mask HEAD places. And it duplicated what the
requirement already asks for. Rejected as a fair implementation of the relay idea; the
direct mask is simpler and faster.

`masked` now looks for recursive input, then output, targets in both directions, as native's
`tryApplySemiMask` does (`isProbeToBuild` only filters small extensions). The probe-to-build
caller keeps the marked build side (`Masked.to`), so the extend's input flag is set and the
physical mapper wires the mask. Probe-to-build pipelines already make the build depend on the
accumulated probe side, so the mask is complete before the extend runs.

## Measurements

Laptop, warm, 16 workers, `time.py` (3 rounds of 3 passes over 5 bindings, minimum), HEAD
(73fa78d2) against this tree in the same session.

- Plan changes: of all SNB Interactive and BI, FinBench, LSQB and custom queries (SF0.1), only
  ic3's plan changes (bi15, bi19 and bi20 fail to parse in both).
- ic3: 491-511 ms (HEAD) against 99-103 ms, identical rows. Native on AWS: 51.8 ms.

Scope: one laptop, SF0.1, one query; not an AWS gate. Re-open if the AWS matrix shows a
probe-to-build mask over a recursive build that costs more than it saves (the accumulate of a
large probe side), which the native size test (probe smaller than build) should rule out.
