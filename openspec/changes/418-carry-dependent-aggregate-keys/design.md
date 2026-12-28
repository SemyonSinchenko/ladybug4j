# Design: Carry dependent aggregate keys

## Context

ic5 (SNB SF0.1): `WITH DISTINCT otherPerson` grouped by the node's internal ID and all 17 of its
properties (projection pushdown expands the node), `WITH forum, collect(otherPerson) AS
otherPersons` grouped by `forum._ID`, `forum.title` and `forum.id`, and the correlated `OPTIONAL
MATCH` deduplicated its outer rows by `[otherPersons, forum._ID]`. Native
`AggKeyDependencyOptimizer` carries dependent keys as payloads; only its node-value case ran here,
at planning (decision "A node/rel value used as an aggregate or DISTINCT key becomes a payload of
its `_ID` key").

## Decisions

### Native rules, with a sound primary-key test

Bottom-up over aggregates and distincts, as native: a property, node or relationship value of a
variable whose identifying key is a key becomes a payload; a `COLLECT` result is recorded with its
aggregate's remaining keys and becomes a payload of a later key set that determines them.
Identifying keys are internal IDs and primary keys. Native `isPrimaryKey` accepts a property that
is the primary key of every bound table, which merges `Post 5` and `Comment 5` under `message.id`;
here a primary key identifies only a single-table property (as in
`RemoveUnnecessaryDistinctOptimizer`). Beyond native, a collect's group key may be determined by
the later keys rather than present among them (a group key that became a payload of its node's
internal ID); native requires every group key name present.

### Groups, the result distinct, and payload types

A key moves only when it shares its factorization group with a key that determines it, so the
hash aggregate never sees a payload unflat outside its key group. The distinct whose keys are the
result columns (an unordered `RETURN DISTINCT`) keeps its keys, because the result columns follow
them. The physical mapper accepted only node and relationship payloads; the payload store copies
by layout, so any supported layout is now accepted. Spilled runs already write payload columns in
execution layout (`AggregateSpillQueriesTest.dependentKeyPayloadsSpillAndMatch`).

## Measurements

Laptop, warm, 16 workers, `time.py` (4 rounds of 3 passes over 5 bindings, minimum), HEAD
(73fa78d2) against this tree (416-420 included), two interleaved passes each, same session; then
one profiled run each.

- Plan changes at SF0.1: ic1, ic3, ic4, ic5, ic7, ic10, ic11, ic12, is7, bi2, bi3, bi9, bi11,
  bi13, bi14, bi16, tcr1, tcr2, tcr8, tcr11 (besides 417's). Rows identical everywhere.
- ic5: 1,684-1,714 ms against 1,623-1,647 ms (about 4%). `WITH DISTINCT otherPerson` 215 ms to
  84 ms of operator time; the correlated deduplication 285 ms to 264 ms, since the carried list is
  still copied as a payload. Most of ic5 remains the collect of node structs and the `IN` filter
  over them (draft 424).
- The other changed queries moved within this session's noise (ic1 22-26 ms both, ic10 51-56 ms
  both, ic12 214-224 ms both, is7 3.2-4.1 ms both, tcr1/2/8/11 within 15%).

Scope: one laptop, SF0.1, warm; not an AWS gate. Re-open if a carried key's payload copy costs more
than its hashing did (wide payloads over few groups).
