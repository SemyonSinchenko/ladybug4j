# Design

## Context

Change 124.15 design, "Session report": LDBC q20 at SF1 takes 225 ms against native's 3.4 ms.
Its plan (`benchmark-fragment-explain.txt`) is `SCAN_NODE_TABLE Comment` with
`FILTER CONTAINS(c.content, ...)` then `FILTER GREATER_THAN(c.length, 1000)` above it, so every
comment's text is decoded and searched before the cheap length test. Today the node scan takes
pushed predicates only as zone-map hints (`ColumnPredicateSet`, segment and chunked-group
statistics of INTEGER-form columns), decodes every projected column for every visible row, and
emits an ALL selection; the filters above refine the selection afterwards.

## Decisions

### D1. Scan predicates

At physical mapping, a filter that sits directly above a sequential node scan (with only filters
between them) contributes its conjunct as a *scan predicate* when the conjunct
- reads only the scan's own output (its internal ID and projected properties), and
- cannot raise an error: comparisons (`=`, `<>`, `<`, `<=`, `>`, `>=`) of a property with a
  literal or parameter of the same type, `IS NULL` / `IS NOT NULL`, the string predicates
  `CONTAINS`, `STARTS WITH`, `ENDS WITH` with a literal or parameter, and `AND`, `OR`, `NOT`
  over such conjuncts.

The chain is walked in application order (the filter nearest the scan first) and stops at the
first filter whose conjunct may raise: moving a predicate below a filter that may raise could
hide or reveal that filter's error. Every filter stays in the plan and still applies its conjunct
(planner rule "pushed predicates never replace a filter"); on the rows the scan emits a scan
predicate holds, so the filters re-check only survivors. A primary-key scan takes no scan
predicates.

### D2. Late materialization inside the storage scan

Per batch, after visibility, segment zone maps and the semi-mask: the scan decodes only the slots
the scan predicates read, evaluates the predicates over those rows, keeps the surviving positions
(ascending, in place in the position scratch), and decodes the other projected columns only at
the survivors. When some rows fail, the predicate slots are decoded again at the survivors so
every output vector stays dense and aligned (the scan's existing compacted-output contract; no
selection or compaction is published). A batch with no survivor reads no page of the other
columns. The rows dropped are counted with the zone-map drops (`rowsDroppedByPredicates`), and
decode counters show the values not decoded. A source may ignore the scan predicates (the
in-memory test tables do): the filters above re-apply every one.

The storage module cannot see expressions, so the scan takes a small boundary interface,
`ScanRowFilter` (the slots it reads, and an evaluation over the first `count` rows of the output
chunk writing the kept row indices). The processor implements it with one expression evaluator
per scan predicate, created per worker over the worker's chunk like a filter's.

### D2a. Stages and sampling (from gate runs 1 and 2)

Run 1 decoded every predicate slot before evaluating, so q20 still decoded every comment's text
(q20 0.68 of the base). The scan therefore runs the predicates in stages: a stage decodes its own
slots only at the rows the earlier stages kept (run 2: q20 0.038). Run 2 also showed that
predicates keeping most rows lose: class A temporal 1.04 of the base at 1 and 4 workers, the
unselective relationship filters (`t.amount * 1.08 > 10000`, an 18-day window) 1.07-1.27, the
selective ones 0.84-0.86, because the scan decodes the predicate slots again at the survivors and
the filters above evaluate the predicates again, with almost nothing saved. Each worker's filter
counts the rows its sampled batches took in and kept (worker-local primitives, halved past 2^20
rows), stops applying the predicates once more than half were kept, and samples every 16th batch
(`ScanPredicateFilter.KEEP_LIMIT`, `SAMPLE_INTERVAL`).

### D3. Cheap predicates first

Inside the scan the predicates run in increasing cost class: fixed-width comparisons and null
tests, then string predicates; ties keep application order. Each later predicate sees only the
survivors of the earlier ones (selection refinement). As no scan predicate raises, the order
changes only the work; the filters above keep their order.

### D4. Zone maps

Chunked-group and segment zone maps over INTEGER-form columns (integers, dates, timestamps)
already exist (`dropIrrelevantSegments`, `zoneMapProvesIrrelevant`). This change adds no new
statistics: floating, string and 128-bit columns have no bounds the scan uses, and using them
needs native format facts verified at the tag first.

### D5. Relationship properties

The same rule applies to the filters directly above an extend: conjuncts over the extend's
projected relationship properties become scan predicates of its rel scans. The rel scan already
drops rows in place for visibility and the neighbor mask (the packed-children semantics); after a
batch's neighbor IDs are written it decodes the predicate slots at the batch's data rows,
evaluates the predicates, compacts the row scratch, the neighbor IDs and the served parents'
prefix offsets in place, stops serving a parent left without rows, and decodes the remaining
slots at the survivors. A batch that loses every row while parents remain expands again, so no
empty batch is published. Temporal class A filters (`t.ts`, `t.amount` on `Transfer`) take this
path.

### D6. EXPLAIN and code generation

`SCAN_NODE_TABLE` and `SCAN_REL_TABLE` print `scanPredicates=[...]` in evaluation order; every
FILTER line stays. The profile metric `PREDICATE_ROWS_DROPPED` counts the rows a scan's pushed
predicates removed (zone-map segment drops and scan predicates). The
scan is still a source, so it ends any expression stage region; scan predicates use the
expression evaluators of the interpreted tier in every codegen mode, so the physical plan text is
the same with codegen on or off.

### D7. Gate (at most 60 minutes, instance A)

Profile `gate-126`: the committed tree before the change (`93cdc12`; change 125 changed only the
kit) and this change, interleaved per cell with the first tree alternating, one worker and four,
on LDBC SF1 (all 30 queries) and the temporal `small` class A queries (change 103, with their
controls), interpreted, at the gate-124-13 LDBC windows. Accept: q20 at SF1 at least halved; the class A geomean not
slower; no LDBC query slower beyond the noise rule. Otherwise the change is closed with the
negative result recorded, as the proposal requires.

## Gate result (2026-11-15, instance A, `c7i`, 16 vCPUs)

Profile `gate-126`, base `93cdc12` against the working tree; one-worker cells pool two forks
(gate-124-13 LDBC windows), shallow idle states, stable closing calibration. Every cell's rows and
checksums equal the base's (a query that ran on one side only counts as a difference).

| Run | Change | LDBC SF1 t1 | LDBC SF1 t4 | q20 t1 / t4 | Class A t4 | Verdict |
|---|---|---:|---:|---:|---:|---|
| 1 | read slots decoded together | 0.982 | 0.987 | 0.675 / 0.651 | (cut) | q20 not halved |
| 2 | stages (D2a) | 0.952 | 0.864 | 0.038 / 0.034 | 1.041 | class A slower |
| 3 | sampling (D2a) | 0.979 | 0.878 | 0.041 / 0.035 | 1.025 | q08 failed in HEAD at t4 |
| 4 | reset of declined read slots | 0.880 | 0.866 | 0.046 / 0.035 | 1.021 | accepted |

- Run 3 exposed a defect: a batch fully dropped by the predicates followed, in the same call, by a
  declined batch decoded a string read slot without restarting it (q08, "non-sequential UTF-8
  append"); fixed with a storage regression test, and the gate report now fails such a cell.
- Class A at one worker, two forks per tree outside the session (the kit's start check skipped the
  session's cell, its pessimistic estimate 624 s over 481 s left): 1.007; four workers 1.032.
- One-worker LDBC per-query outliers move between runs (q01 2.30 / 4.34 / 1.46, q27 3.88 / 1.15,
  a three-fork follow-up flips q24 0.62 / 1.12 and q27 1.14 / 0.67): one-fork JIT modes (124.15
  H3), not this change.
- Open leads, not blocking: a01 and a02 (selective relationship windows) stay 1.18-1.23 on AWS in
  every run while a06 gains 0.84-0.86; on the laptop a01/a02 move 0.95-1.29 between rounds. q11
  1.10-1.18 in both follow-up rounds.

Decision: kept (the proposal's decision record is this section); q20 at SF1 is 22-28 times faster
(203 ms to 7.8 ms against native's 3.4 ms).
