# Proposal: Choose scan predicate paths by measured time

Status: draft stub. Codegen block, from change 411-7 and the 411-10 gate (2026-12-29). The maintainer accepted
the adaptive default with these losses; this part removes them.

## Why

In adaptive mode a generated in-scan predicate (`GeneratedScanPredicate`) is compiled at prepare and
always runs; 411-7's measured per-morsel choice covers regions and operator stages only. Gate run 3
(AWS c7i, types-medium, 8 workers, one round): every `*-filter-10` query except i64 lost 10-32 % to
interpreted (f 1.32, d 1.19, dn 1.17, u16 1.15, i16 1.13, i128 1.11, u32 1.10), while at 1 worker the
same filters won (0.89-0.96). On the gate host, f-filter-10 took 3.94 ms interpreted against 5.11 ms
adaptive; the generated predicate loop cost the same CPU per execution at 1 and 8 workers (129 and
133 samples), but the interpreted dense kernel (`LessThanKernels.denseUF`, `appendPositions`) fell
from 139 to 92 samples per execution at 8 workers, for a reason not found. `lessThanFloat` is inlined
into the stage at both worker counts (PrintInlining).

## What Changes

1. Find why the interpreted dense kernel gets cheaper per execution at 8 workers (and whether the
   generated loop could too).
2. Give scan predicate stages the 411-7 choice: per predicate stage key, compile on the adaptive
   trigger instead of at prepare, warm up as regions do, and choose per morsel by sampled measured
   time with the same margin and exploration.

## Gate

types-medium at 1 and 8 workers: no `*-filter-*` query above 1.05 against interpreted; the scan
filter wins at 1 worker kept.

## Capabilities

codegen/fused-stages, storage/provider-contract (scan predicates), decided in the design.
