# Proposal: Write string results from fused stages

Status: draft stub, from change 422 (2027-01-01). Not implemented; scope to be designed.

## Why

A generated region writes only fixed-width outputs. An expression whose result is a `STRING` and that is
neither compared nor consumed inside the region (a projected or grouped `CASE`, `COALESCE`, `LOWER`, `CONCAT`)
stays scalar, and so does the part of the region that feeds it. Change 422 removes the string result where
it is compared with a literal or parameter (the comparison is distributed over the alternatives); it cannot
remove a string result that is returned or grouped.

Evidence (laptop, LDBC SNB SF1, warm, custom/boolean b2 ported to the SF1 schema; indicative only):

- b2 groups by a four-way `CASE` with `STRING` constants. At 12 workers its pipeline takes 6.8 s of CPU, of
  which the filter is 1,949 ms and the scalar string `CASE` projection 1,395 ms. The same query with integer
  codes (`b2n`) runs the filter and the `CASE` in one generated region at 1,542 ms. A string output could save
  about 26 % of b2's pipeline CPU.
- 1 worker, ms (interpreted / eager / adaptive): b2 4,206 / 7,795 / 3,966; b2n 3,540 / 4,418 / 3,068.
- In the LDBC, compute, ldbc-shapes, LSQB, scenario, temporal, types and fanout corpora, no generated region
  falls back on a string `CASE`; one `LOWER` and one `CONCAT` fall back with "no string output". The reach in
  the suites is b2-like grouping keys only.

## What Changes (candidate)

- A fused expression whose `STRING` result is chosen from its operands (columns or constants) writes a
  selection of borrowed views, or offsets plus data, under the borrowing ABI, with no per-row object.
- Measure b2 and the compute workload's string queries, with a reach audit first.

## Also noted

b2 in eager mode (7,795 ms) is much slower than interpreted (4,206 ms) at 1 worker; an operator stage loses.
Not reproduced on AWS: 422's gate (c7i host C, warm, 1 worker, 2 forks) measured b2 at 5,142 / 5,146 / 5,145 ms
(interpreted / eager / adaptive). Check it on the laptop before or with this change (it may belong to 446).

## Capabilities

### Modified Capabilities
- `codegen/fused-stages` ("CASE forms that stay scalar")

## Impact

`codegen` (emitter, region outputs), `processor` (vector outputs of a region).
