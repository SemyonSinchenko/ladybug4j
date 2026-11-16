# Design

## Context

Change 129 design, "Gate runs", and its second profile (`d0001-filter-10`, `d0001-sum`).

## Decisions

### D1. Window bounds

A window held across bound batches keeps frames pinned while the operators above the extend run.
Three bounds limit that:
- one CSR node group, the unit the headers are decoded for;
- at most 64 bound batches;
- the scan's 64-page pin capacity, unchanged.

The extend's peak pins therefore stay what one batch could already hold. A failure, a group change,
and close still return every pin.

### D2. Gate `gate-129-2`

Accept: the fan-out ladder at one worker faster than 129's tree (geomean at most 0.95); no fan-out,
typed-extend or LDBC cell slower beyond the noise rule (1.03); results the same.

### Gate result (2026-11-15): kept under the maintainer's "do as you recommend"

Instance A, `gate-129-2` 21:54-22:50 UTC, the 129 tree (`t129`) against HEAD. A follow-up on the
same instance under shallow idle states ran LDBC SF0.1 at one worker, three forks per tree, in
two rounds, and SF1 at four workers, whose HEAD cell the kit had skipped.

| Cell | HEAD / base |
|---|---:|
| Fan-out ladder, 1 worker | 0.970 |
| Fan-out ladder, 4 workers | 0.933 |
| Typed extend shapes, 1 worker | 0.908 |
| LDBC SF0.1, 1 worker: gate / follow-up rounds 1 and 2 | 1.054 / 0.932 / 1.021 |
| LDBC SF0.1, 4 workers | 1.002 |
| LDBC SF1, 4 workers (follow-up) | 0.985 |

Results were the same in every pair. D2's ladder bar (0.95 at one worker) is missed. The gain is
3-9 % in the extend cells, smaller than the profile's 10 %: consecutive bound nodes of these
fixtures often serve from already decoded windows, which pin nothing. The LDBC one-worker excess
in the gate cell is fork noise: the follow-up rounds give 0.932 and 1.021, with different
outlier queries each time (q18, q10 and q11 near 2.5x in one round, not in the other). The
change is kept because it lowers pin traffic, regresses nothing, and the next fixes measure on it.
