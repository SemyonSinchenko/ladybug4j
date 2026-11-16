# Design

## Context

Change 124.15 design, "Session report"; the per-row fit and plans are in its scratch notes, the
committed evidence is this change's proposal and the provenance notes it adds.

## Decisions

### D1. Native first

No plan change without the native `v0.22.1` plan for the same query and the source lines that
produce it; a divergence from native needs a recorded reason.

### D2. One query, one fix, one golden

Each fix updates the plan golden of its query and adds a unit test over in-memory tables for the
rewrite; results stay equal to native's on the LDBC regression set at SF0.1 and SF1.

### D3. Gate (at most 60 minutes)

Accept per fix: its query's per-row cost at least halved at SF1, no LDBC query slower beyond the
noise rule.

### D4. Analysis: two premises did not hold (task 1.1)

Native `PROFILE` (`lbug` v0.22.1, warm third run, one CPU) and Ladybug4j's profiler at SF0.1 and
SF1 on instance A, with the source facts in
`fixtures/native-v49/provenance/plan-and-access-path-native-facts.md`:

- **q17:** native plans the same `FLATTEN` and `QUERY_PRIMARY_KEY_LOOKUP` on `Tag` keyed by
  `t._ID`. Ladybug4j's lookup already resolves the internal ID to its offset without an index
  probe. The per-row cost was the property read instead: every key that left the decoded window
  decoded the whole 2048-row window of `t.name`. At SF1, 2112 lookups spent 78 ms in the operator
  (about 37 µs per key, profiler on one CPU). Native's `NodeTable::lookupMultiple` reads one row
  per key.
- **q03:** the same shape as native's: a hash primary-key scan, two extensions and two lookups.
  At SF0.1 the post does not exist, so neither lookup runs. At SF1 each of the two lookups
  decoded a 2048-row window of one or two string columns. That window decode is what scales.
- **q29:** native builds the same semi mask and scans Post under it with `CONTAINS`, then
  hash-joins. Its only lead is the start: a secondary ART index scan on `Person.firstName`.
- **q09 and the moderate gaps:** 12 of the 15 analysed queries start in native from a secondary
  ART index scan (`SECONDARY_INDEX_SCAN`, printed as `PRIMARY_KEY_SCAN_NODE_TABLE … Index: ART`),
  where Ladybug4j scans and filters. Apart from that start, every plan has native's operators. q19,
  without an index start, has the same plan; its cost is in the hash-join probe loop.

Maintainer decision 2026-11-15:
1. q17 keeps the lookup and reads only the key's row (D6).
2. q29 keeps its plan; a selective-side extension would be an unrecorded divergence from native.
3. The secondary ART index scan rule (the `SecondaryIndexScan` placeholder) goes to a new change.
   The storage layer already validates and traverses native ART indexes; the optimizer rule and
   the physical scan are missing.
4. The remaining per-row gaps have native's plans, so they are loop costs, left to change 132.

### D5. Gate (replaces D3's accept rule)

Profile `gate-127` of the remote kit, at most one hour on instance A. The base tree `t126` was
packed on instance A from the tree whose gate accepted change 126; HEAD is the working tree.
The gate runs LDBC SF1, then SF0.1, at 1 and 4 workers, with the cells interleaved. Each
one-worker cell pools two forks, and the windows are those of `gate-126`.

The gate accepts when all three hold:
- For q17 and q03 at both worker counts, HEAD's per-row cost is at most half the base's. The
  per-row cost is the SF1 median minus the SF0.1 median, over 0.9. Without the SF0.1 cell, the
  rule uses the ratio of the SF1 medians, which overstates a per-row ratio below one.
- Every query returns the same rows and checksum.
- No cell's geomean is slower than 1.03.

### D6. One-row node lookup

`NodeTableScan.lookup(offset, output)` mirrors native `NodeTable::lookup`:
- It finds the node group and the chunked group of the offset, and opens their columns, which
  reads no page.
- It checks committed visibility for the one row and decodes each projected column at that single
  position.
- It ignores the semi mask and row filter, and leaves an opened range where it was.

`QueryPrimaryKeyLookup` calls it per resolved key and keeps the decoded row while the next key
is the same. Its output contract and allocation budget are unchanged. The in-memory source
implements the same visibility rule, and the conformance test compares the lookups of both
sources.

### Gate result (accepted 2026-11-15)

Instance A, `gate-127` 15:18-15:47 UTC under shallow idle states. The kit skipped the SF0.1
one-worker cells before they started: its pessimistic estimate was 1560 s with 959 s left. A
follow-up on the same instance and idle states ran them, each with two forks. It also ran q01,
q03, q04, q16, q17, q24 and q28 at SF1 with one worker, in two rounds of three forks per tree.

| Cell | HEAD / base geomean | Results |
|---|---:|---|
| SF1, 1 worker | 0.980 | same |
| SF1, 4 workers | 0.913 | same |
| SF0.1, 4 workers | 0.972 | same |
| SF0.1, 1 worker (follow-up) | 0.991 | same |

| Per-row cost, HEAD / base | 1 worker | 4 workers |
|---|---:|---:|
| q17 | 0.133 (follow-up rounds 0.132, 0.138) | 0.123 |
| q03 | 0.500 (follow-up rounds 0.35, 0.46) | 0.495 |

q17 at SF1 with one worker: 77.8 ms to 15.5 ms. q03: 1.04 ms to 0.60 ms.

In the gate's SF1 one-worker cell, q16, q24 and q04 were 2.3-3.4x slower. HEAD's q16 there had
a minimum of 1.44 ms against a median of 5.45 ms, so one of the two pooled forks ran slow. In the
three-fork rounds these ratios changed direction: q01 1.48 then 0.41, q04 1.29 then 0.36, q16 1.61
then 0.79. That is one-worker fork noise (124.15 H3), not a regression.
