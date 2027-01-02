# Proposal: Write computed string results from fused stages

Status: draft stub, from change 518 (2027-01-02). Not implemented; scope to be designed.

## Why

Change 518 writes a projected `STRING` `CASE` from a fused stage only when every result is a constant
(a literal, a parameter or null): the stage chooses a slot code and the region copies the constant
after the stage. A string result whose bytes come from a column or a function (`CASE` returning a
column, `COALESCE`, `LOWER`, `CONCAT`, `SUBSTRING`) still keeps its region scalar, with the reasons
`CASE result is not fixed-width` and "no string output".

Evidence: the reach audit in change 518's proposal (from change 422, laptop, LDBC, compute,
ldbc-shapes, LSQB, scenario, temporal, types and fanout corpora) found one `LOWER` and one `CONCAT`
region falling back with "no string output" and no column-returning string `CASE`. No measured query
is known to win yet; the first step is a wider reach audit (the LDBC interactive and BI queries, the
Python examples) and a measurement of the fallback regions' interpreted share.

## What Changes (candidate)

- A second output form for fused stages: per selected row, a borrowed view (source segment, offset,
  length) of an operand column, or bytes computed into a per-batch arena, written once per batch into
  the `STRING` output through the same writer change 518 uses, with no per-row object.
- Only if the reach audit finds a query whose fallback region costs a measurable share.

## Capabilities

### Modified Capabilities
- `codegen/fused-stages` ("CASE forms that stay scalar", "A CASE of string constants writes strings")

## Impact

`codegen` (emitter, region outputs), `function` (string kernels' fused forms).
