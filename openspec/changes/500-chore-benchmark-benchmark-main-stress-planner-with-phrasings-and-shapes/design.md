# Design: Stress the planner with equivalent phrasings and synthetic shapes

## D1. What counts as an equivalent phrasing

A rewrite qualifies when, for every database of the schema, it returns the same multiset of rows
(the same rows in the same order under a total `ORDER BY`), and a user who knows openCypher would
expect it to cost the same. Each catalog entry states its argument and its preconditions; the
generator applies an entry only where its preconditions hold on the parse tree and binder
output (types, labels, nullability), never by text matching. Native `v0.22.1` is not the judge:
when native also plans two phrasings differently that is a native limit, not a reason to keep it.

## D2. The first catalog

Mechanical (generated from the parse tree):

| Id | Rewrite | Precondition |
|---|---|---|
| `tautology` | add `1 > 0`, `true` or `1 = 1` as a conjunct of a `WHERE`, or a `WHERE true` | none |
| `conjunct-order` | permute the conjuncts of a `WHERE` | no conjunct can fail with an error the others would have filtered out (division, casts) |
| `operand-order` | `a = b` → `b = a`, `a < b` → `b > a` | none |
| `singleton-in` | `x = lit` → `x IN [lit]` | none |
| `inline-map` | `WHERE n.p = lit` ↔ `(n {p: lit})` | the node's first mention, not optional |
| `comma-order` | permute the comma-separated patterns of one `MATCH` | none |
| `chain-direction` | write a linear chain from its other end | none |
| `name-relationships` | name an unnamed relationship with a fresh variable | none |
| `with-star-return` | `WITH *` before `RETURN` | variables in scope |
| `with-star-where` | `MATCH … WHERE c` → `MATCH … WITH * WHERE c` | not `OPTIONAL MATCH` |
| `explicit-with` | `WITH *` ↔ `WITH` listing every variable in scope | none |
| `parameter` | a literal ↔ a parameter of the same value and type | the plan cache's normalization (draft 425) is the other half |
| `count-star` | `count(*)` ↔ `count(n)` for a bound node `n` | `n` is not from an `OPTIONAL MATCH` |
| `skip-zero`, `huge-limit` | `SKIP 0`; `LIMIT` above any possible row count | none |
| `distinct-return` | `RETURN DISTINCT x` ↔ `WITH DISTINCT x RETURN x` | none |
| `one-hop-range` | `-[:r]->` ↔ `-[:r*1..1]->` | the relationship variable is unused |

Hand-written (variant files next to the originals), from the twin benchmark project's engine
ports (`queries/snb-interactive/NOTES.md` there) and common idioms:

- node equality and `IN [n1, n2]` against the same tests on `id`;
- `collect(n)` and `NOT n IN list` against `collect(n.id)` and `NOT n.id IN list`;
- a chained comparison `a > x >= b` against two conjuncts;
- `head(collect(x))` after an `ORDER BY` against an arg-max with `ORDER BY … LIMIT 1`;
- a pattern predicate in `WHERE` against `EXISTS { … }`; `size(pattern)` against `COUNT { … }`;
- one `MATCH` split into two clauses over the same variables, only where the relationship types
  differ (relationship uniqueness spans one `MATCH`);
- the anchor node matched in its own clause first (`MATCH (p {id: $x}) MATCH (p)-…`);
- `OPTIONAL MATCH … WHERE x IS NOT NULL` against `MATCH`, only where the optional part is the
  last clause before the filter.

## D3. Plan stability in `check`

A plan fingerprint is the optimized logical plan's join encoding (`LogicalPlan.encodeJoin`)
plus, per physical operator in plan order, its kind, its index and SIP choices and its
build/probe side, with variable names replaced by their position of first mention (so a renamed
or newly named variable does not count). The test optimizes every original and every applicable
variant over the committed benchmark-small fixture statistics and over fixed SF1-shaped
statistics (from `PlannerStatistics` of the SF1 datasets, committed as a small manifest), and
compares fingerprints. It runs no query and opens no dataset, so it fits `check` (tag `slow` if
the corpus times the catalog grows beyond a few seconds).

Some rewrites legitimately change the fingerprint without changing cost (`with-star-return`
adds a projection). Those entries declare an "equal up to" set (for example projections and
payload columns), so their fingerprint drops those parts; they still fail on a different join
order.

A committed allowlist `phrasing-allowlist.json` records each known difference: query, rewrite, the
draft that fixes it. The test fails on an unlisted difference and on a listed one that has
disappeared, so the list only shrinks and every fix removes its own lines. It starts with the
`PatternOrderPlanningTest.ORDER_SENSITIVE` queries (q07, q18, q19, q24, q28 after change 503; draft
508) and the LDBC reversals change 498 left (2 of 16 comma reorders, 3 of 33 chain reversals at
SF0.1 as of change 498; re-count after 503). The single-rewrite tests of changes 496-499 and 504
(`PassThroughFilterPlanningTest`, `OperandOrderPlanningTest`, `PatternOrderPlanningTest`,
`WithStarPlanningTest`) are replaced by the catalog test where the catalog covers their rewrite with
the same assertions (join encoding and rows), and kept otherwise.

## D4. The phrasing workload

`benchmark/harness/workload/phrasings/` holds the generated variants as a matrix workload: one
group per original, its variants as members, results checksums equal across a group. The report
gives each member's median ratio to its original with a noise twin of the original, at 1 and 8
workers, warm, adaptive. The gate fails a member above 2x of its original and more than 1 ms
slower, unless the allowlist names it. AWS, maintainer-run; locally only a smoke of a few groups.

## D5. Why not fuzz

A random query generator (draft 404 fuzzes through Bolt for correctness) finds crashes and wrong
results; it does not find a planner that is tuned to the wording of the gated queries, because
its queries are not the ones we tune on. Mutating the corpus keeps the stress where the tuning
happened.

## D6. The synthetic shape workload (from draft 473)

A small generated workload: pinned seed, one synthetic graph with a cheap and a hub relationship
type, node and relationship properties for selectivity sweeps. Its report is a set of ratios, each
with an ideal value:

- the same pattern written from the cheap end and from the hub end, chains and triangles (ideal 1);
- a middle-node and a middle-relationship predicate at 0.1 % and 10 % (ideal well below 1);
- optional and plain degree histograms (ideal about 1; draft 469);
- `WHERE a.id = $x` against `{id: $x}`, literal against parameter (ideal 1);
- factorizable against cross-endpoint and cross-relationship predicates on 2-hop counts.

Answers are checked across the phrasings of a group. The ratios go to `measurements.md` and the
matrix kit gates them as a regression check (a ratio that moves away from its ideal beyond the
noise twin). It sits next to the compute workload of draft 442.

## Open

- Whether fixed SF1-shaped statistics in a manifest are enough, or the test needs the
  benchmark-small database plus scaled statistics; decided when the fingerprint test is built.
- The threshold (2x and 1 ms) is a first guess; the first AWS run decides it.
