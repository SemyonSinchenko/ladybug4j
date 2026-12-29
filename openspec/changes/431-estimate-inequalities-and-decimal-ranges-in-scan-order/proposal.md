# Proposal: Estimate inequalities and decimal ranges in scan predicate order

Status: draft stub, from the audit of draft 411-4 (2026-12-29). Not measured; needs an audit of
its reach before any change.

## Why

Storage/provider-contract "Scan predicate pass estimates" gives `0.1` to every conjunct that is
neither an equality nor an ordered comparison with a folded literal. Two shapes in the benchmark
sets rank badly for that reason:

- An inequality such as `n.x % 7 <> 3` or `n.dt <> date(...)` keeps most rows, but its `0.1` puts
  it before a range that keeps 80 % (types core q5, q9, q13, q17, q21, q25, q29, q55, q66, q70,
  q74 on types-small: the inequality runs first on every row).
- DECIMAL ranges with a cast literal (`t.amount < CAST(20000, DECIMAL(18, 2))`, temporal-medium
  q21/q23/q25/q27, types q49/q52/q63) get `0.1`, not the share of the persisted range, although
  the comparison is with a folded literal.

## What Changes (candidate)

- `<>` over a column: `1 - 1/NDV` (or `1 - 0.01` without an NDV); `<>` over an expression of one
  column: `0.9`. `NOT` of an estimated predicate: one minus its estimate.
- DECIMAL ordered comparisons with a folded literal use the range share when the statistics carry
  the column's decimal `[min, max]`.
- Order only; owned-predicate rules ("A default selectivity is no estimate") unchanged unless the
  audit shows they should use the new estimates.

## Audit first

Time both orders of the listed queries (interpreted and adaptive, 1 worker); close the change if
no query gains beyond noise. The sampled-predicate policy already stops applying an unselective
sampled predicate, which may hide the cost.

## Capabilities

### Modified Capabilities
- `storage/provider-contract` ("Scan predicate pass estimates")

## Impact

`storage` (`ScanPredicates`, statistics), `planner` (pass estimates).
