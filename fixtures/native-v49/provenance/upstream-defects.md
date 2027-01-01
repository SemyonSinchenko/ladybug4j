# Native Ladybug v0.22.1 defects found while building Ladybug4j

One table of the native defects Ladybug4j found, with their upstream status and what Ladybug4j does
instead. Native is the oracle for format and for questions native answers correctly; it is not the
specification where it is wrong. Status as last recorded (2026-12-10); "to report" means no upstream
issue is known. When an upstream fix lands in a release that Ladybug4j targets, update the row.

## Correctness risk inherited by the native reader

| Defect | Upstream | Ladybug4j today |
|---|---|---|
| Hash-index slots written by a v0.22.1 checkpoint can make primary-key lookups miss | Fixed on upstream main after the tag, commit `e38232146` | **Inherited**: Ladybug4j probes native hash slots the way native does, so a lookup that misses natively also misses here. A rebuilt index (`I0`) does not have the defect. Not yet covered by a fixture or test |

## Semantic defects (Ladybug4j diverges)

| Defect | Upstream | Ladybug4j |
|---|---|---|
| `CASE x WHEN NULL` matches every row | #1549, fixed by PR #1554 (merged 2026-11-10, unreleased) | Standard semantics |
| CASE evaluates every branch on all rows, so errors depend on other rows | #1549, fixed by PR #1558 | Each branch runs only on its own rows |
| AND/OR without short-circuit; `x = 0 OR 10/x > 1` fails, depending on filter order | #1660, open | Own short-circuit rules; only error-free conjuncts move |
| CASE simplification drops an aggregate | #1484, fixed | Guard |
| `'abc' CONTAINS ''` returns false | Fixed upstream (`b786c7ea4`, before the tag) | Returns true |
| NaN `<` / `<=` return true (`!(a >= b)`); zone maps prune NaN depending on neighbouring rows | to report | IEEE comparison |
| GROUP BY / DISTINCT make one group per NaN row | to report | NaN equals NaN for grouping (top level; nested list keys still compare NaN unequal) |
| ORDER BY puts -0.0 before -inf; `-nan` sorts among negatives | to report | Total order |
| Exact numeric `=` goes through DOUBLE (`2^53+1 = 2^53`) | to report | Exact comparison |
| `WITH a AS k, a AS j` returns columns `j, j` | to report | `k, j` |
| List functions over ARRAY keep the ARRAY type | fixed upstream | `LIST(child)` |
| `RETURN 5.x` silently returns `5`; unsigned negation wraps; INT128_MIN edge cases and casts wrap | to report | Fail or checked overflow |
| `FACTORIAL` above 20 wraps silently (`factorial(21)` = -4249290049419214848) | to report | Overflow error |
| `FLOOR` and `CEIL` over `INT8` to `INT64` and `UINT8` to `UINT64` round-trip through a double (`arithmetic_functions.h:22-44`): `floor(9223372036854775807)` = -9223372036854775808, `floor(18446744073709551615 :: UINT64)` = 0, `floor(9007199254740993)` = 9007199254740992 | to report | The operand |
| `SIGN(DOUBLE)` reads the double's bits as an `INT64` (`vector_arithmetic_functions.cpp:419-421`): `sign(-0.0)` = -1, `sign(NaN)` = 1 or -1 by the sign bit | to report | Comparison: 0 for ±0 and NaN |
| `SIGN(FLOAT)` reads eight bytes per entry from a four-byte column, past its end (`vector_arithmetic_functions.cpp:423`): `sign(-2.5 :: FLOAT)` = 1 as a constant, garbage over a column | to report | Comparison |
| `ROUND(x, n)` with `10^n` out of the double range returns the x86 default NaN (sign bit set) from `inf / inf` or `0 / 0` | to report | The positive quiet NaN |
| ACYCLIC returns paths that reuse a node (upstream test pins 54 rows) | ask upstream | GQL ACYCLIC over v0..vL |
| DECIMAL `+`/`-` never grow the integer digits (`9.5 + 0.5` overflows DECIMAL(2,1)) | to report | +1 integer digit, capped at 18 for INT64-backed decimals |
| `TIMESTAMP('...+02')` ignores the UTC offset (other units apply it) | to report | Offset applied |
| COALESCE fails depending on other rows in the batch | to report | Evaluated only where needed |
| Top-k drops -0.0 depending on thread timing; top-k null boundary filter drops nulls | to report | Top-k = sort + window; nulls kept |
| SIP semi mask placed below `ORDER BY ... LIMIT` in a WITH: 30 rows instead of 6 (repro below) | report status unknown | Semi masks never go below LIMIT, SKIP or top-k |
| INTERSECT pairs parallel edges one to one (2 instead of 4 rows) | maintainer reporting; no issue number recorded | Cypher n x m |
| INTERVAL `/ 0` crashes (SIGFPE), micros overflow crashes (SIGSEGV), `/ -1` gives 00:00:00, day counts wrap int32; DATE - DATE and TS - TS wrap | #1690, #1691, #1692 (maintainer) | Checked errors (Spark temporal semantics) |
| Timestamp unit conversions wrap silently on overflow | to report | Fail |
| Unflat mark-join probe drops rows with a null key (`discardNull`) | source-read only | Writes false |
| `MAP_EXTRACT` and same-typed UNION export lose information | to report | Information kept (stored union tag wins) |
| Negative small-precision decimals probably export wrongly through Arrow; some casts wrap | to report | Correct value or range error |
| `CastToInt128` from floating point ignores the conversion result (undefined behaviour); C API nested DOUBLE goes through `std::stod("%f")` | to report | Fixtures captured with `lbug_value_get_double` |
| `WITH p RETURN length(p)` fails at execution ("Cannot evaluate ... PROPERTY") | to report | Works |
| Shared-expression alias mutation for `id(a) AS x` | quirk, not reported | Not reproduced |
| `+(STRING, STRING)` runs `CONCAT`'s null-skipping kernel: `NULL + 'b'` is `'b'` (openCypher and native's own list `+` give null) | to report | Null when an operand is null (change 384) |
| `list_sum`/`list_product` wrap on integer overflow: `list_sum([9223372036854775807, 1])` is negative | to report | Overflow error of the scalar operator (change 372) |
| `list_any_value` of an empty or all-null list returns an uninitialized value (0 for `INT64`) | to report | Null (change 372) |
| `list_sort`/`list_reverse_sort` over nested elements (`list_sort([[2,1],[1]])`) fail an `UNREACHABLE_CODE` assertion | to report | Nested order (change 372) |
| `list_reduce` accepts a lambda of one or three parameters and a body of another type than the element, returning undefined values | to report | Binder error (change 372) |
| `list_unique(NULL)` and `list_position` over an untyped `NULL` argument crash the process | to report | Null (change 372) |
| `properties(NULL)` (one argument, an untyped `NULL`) crashes the process with SIGSEGV; reproduced with the released `lbug` CLI v0.22.1 (`RETURN properties(NULL);`) | to report | Unsupported builtin (change 459) |
| A pattern naming an unwound `collect(n)` variable after a `WITH` that carried it (`UNWIND zs AS z ... WITH z, count(x) AS c OPTIONAL MATCH (z)<-[:HAS_CREATOR]-(m)`) binds native's replacement node, whose internal ID the `WITH` dropped: the match becomes an uncorrelated cross product over every node of the table, filtered by `z._ID = z._ID`, so every row counts every match (SNB BI 13 `totalLikeCount` is 134881 for each zombie at SF0.1) | to report | The unwound alias is the node itself, carried by `WITH` like a pattern node; the match stays correlated (change 397) |
| STRUCT (and UNION) relationship properties read through an INTERSECT build list step by the vector's 8-byte value width instead of the struct's row-layout width (`FactorizedTable::readUnflatCol` with a selection vector): later rows read wrong INT64 fields, and a STRING field crashes the process. Reproduced with the released `lbug_cli` v0.22.1 on `csr-scan/nested-rel-db` (tables `P`, `K`): `MATCH (a:P)-[e1:K]->(b:P)-[e2:K]->(c:P), (a)-[e3:K]->(c) RETURN c.id, e2.st, e3.st ORDER BY c.id` gives `{a: 0, b: 768}` for `e3.st` of `c.id = 3` instead of `{a: 3, b: 300}`, and the same query over `sx` exits with SIGSEGV | #1841 | Build-list payloads keep their own vectors; the stored values come back (change 460) |
| ORDER BY after `RETURN` or `WITH` resolves names in the scope before the projection, where the first binding wins: `UNWIND [3, 1, 2] AS x RETURN -x AS x ORDER BY x` sorts by the old `x` (-1, -2, -3), and an alias that hides a variable is not seen | #1971, #1996 | An order key written as a projection item sorts by that item; other names resolve to the new aliases first (-3, -2, -1) (change 449) |
| A property read through a `WITH` alias is named after the original variable: `MATCH (n:P) WITH n AS m RETURN m.id` returns column `n.id` | #1287, #1546 | Named as written, `m.id` (change 449) |
| A path name that is already bound is silently bound again: `WITH 123 AS p MATCH p = (a:P) RETURN p` and two `MATCH p = ...` clauses bind | #1967 | Binder error `Variable p already exists.`, as openCypher's VariableAlreadyBound (change 449) |
| A named path of one node is not a usable path: `MATCH p = (a:P) RETURN is_trail(p)` ends without a result or an error | #1938 | A path with no relationships: `length` 0, `rels` empty, `is_trail` and `is_acyclic` true (change 449) |
| Postfix indexing and slicing bind looser than `IN`: `x IN l[2..2]` parses as `(x IN l)[2..2]` and slices a boolean cast to STRING | #1775 | They bind tighter, as in openCypher: `x IN (l[2..2])` (change 449) |
| A null struct field, or the same struct fields in another order, fail a list or CASE: `[{count: 5}, {count: NULL}]` and `[{a: 1, b: 'x'}, {b: 'y', a: 2}]` are binder errors | #1855, #1870 | A null field of a struct literal takes the type of the field it meets; struct literals with the same field names combine by name (change 449). Struct values that are not literals still fail deterministically |
| `x IN list` and `list_contains` are false, not null, when nothing matches and an element is null (`0 IN [1, NULL]`) | #1816, #1217 | Null (change 453) |
| `ALL`, `NONE` and `SINGLE` (and `ANY`) count a null predicate as false: `none(x IN [NULL, 0] WHERE x = 1)` is true | #1769 | Three-valued: null unless the other predicates decide (change 453) |
| `size`, `substring`, `left`, `right` and `reverse` count CR LF as two characters in an ASCII string and one otherwise (`size('\r\nab')` and `size('\r\nab成')` are both 4) | #1444 | One unit, the grapheme cluster: CR LF is one character (change 453) |
| String extraction clamps an index past either end: `'hello'[-9]` is `h`, `array_extract('hello', 9)` is `o`, `'成績'[3]` is `績` | #1441 | Empty string (change 453) |
| A regex pattern's backslash pairs are halved once more at compile, except for a non-literal `regexp_replace` pattern, so a literal and a row pattern of one text differ and `'a\\b' =~ 'a\\\\b'` is false | #1248 | One unescape (the string-literal rule) for every pattern (change 453) |
| A quantifier predicate that does not read its variable is evaluated once, from the batch's first row (`execQuantifierFunc`), so `any(x IN [1] WHERE p IS NOT NULL)` depends on batch layout | #619 | Evaluated per element like any predicate (change 450) |
| An inline property map is applied again by a later clause that reuses the variable: `UNWIND [20, 30] AS v MATCH (a:A {flag: v}) WITH a MATCH (a)-[:S]->(b)` re-applies `a.flag = v` after the WITH, where `v` is out of scope, and fails with `Cannot evaluate expression with type VARIABLE` | #2005 | The map belongs to the clause that wrote it (change 450) |
| A correlated subquery reading a computed outer value inside an aggregate fails: `UNWIND [10, NULL] AS x RETURN sum(COUNT { MATCH (b:B) WHERE b.id = coalesce(x, 11) })` gives `Cannot evaluate expression with type VARIABLE`; the row form counts 0 for `x` NULL | #1943 | Plans; a null outer value still never correlates (0, as native), draft 485 (change 450) |
| A UNION ALL arm that repeats a column (`RETURN m.score AS c0, m.score AS c1 UNION ALL RETURN 0 AS c0, 50 AS c1`) maps the arms by expression: native returns 50, 50 | #1989 | Columns line up by position: 0, 50 (change 450) |
| A `WITH` predicate `NOT EXISTS { MATCH (b) }` over an optional node that is null returns no rows: `MATCH (a:A) OPTIONAL MATCH (a)-[:S]->(b) WITH a, b WHERE NOT EXISTS { MATCH (b) } RETURN a.id` is empty where `a` 2 and 4 have no `S` edge | #1942 | The nodes without an edge (change 450) |
| A null test of the step relationship in a recursive predicate, `-[e:S*1..2 (r, n \| WHERE r IS NOT NULL)]->`, crashes the process with a segmentation fault | #1956 | Tests the step's internal ID: every walk (change 450) |
| A cast of text to `DECIMAL(p, s)` accepts malformed text: `CAST('-' AS DECIMAL(4, 1))` and `CAST('.' AS DECIMAL(4, 1))` give 0.0, every point moves the scale so `'1.2.3'` gives 12.30 at scale 2, and the text after the first dropped digit is never read, so `'1.234x'` gives 1.23 while `'1.23x'` fails (`tryDecimalCast`, `cast_string_non_nested_functions.h`) | to report | Conversion error `Cast failed. <text> is not in DECIMAL(p, s) range.` (change 396) |
| A cast of text to `DOUBLE` or `FLOAT` checks for a leading `0` followed by a digit on the first character only, before the sign: `'01.5'` fails but `'-01.5'` gives -1.5 (`tryDoubleCast`) | to report | `'-01.5'` fails as `'01.5'` does (change 396) |
| Decimal `%` casts both operands to the remainder type `DECIMAL(min(p1 - s1, p2 - s2) + max(s1, s2), max(s1, s2))` (`matchToOutputLogicalType` on `DecimalModulo`), so the operand with more integer digits fails the cast before any remainder is computed: `CAST(123.45 AS DECIMAL(5, 2)) % CAST(1000 AS DECIMAL(6, 0))` fails with `Decimal Cast Failed: input 1000 is not in range of DECIMAL(5, 2)`, `CAST(12.345 AS DECIMAL(5, 3)) % CAST(0.1 AS DECIMAL(2, 1))` with `input 12.345 is not in range of DECIMAL(4, 3)`, and `1000 % CAST(7.5 AS DECIMAL(4, 2))` with `To Decimal Cast Failed: 1000 is not in DECIMAL(4, 2) range` | to report | The remainder at the larger scale, 123.45, 0.045 and 2.50 (change 513) |

## Performance and robustness (no divergence needed)

| Behaviour | Note |
|---|---|
| INT128 division loops bit by bit | `u64-expr` 34 s vs 0.57 s, `i128` 62 s vs 1.5 s on the typed workload; exclude from thesis geomeans |
| Variable-length paths enumerate all paths before filtering | length-4 temporal class C queries exceed 600 s natively |
| Buffer pool exhaustion on temporal `b02_fan_in_window_ctl` at `large`; timeouts at 4/16 load clients | native limits, not Ladybug4j defects |
| q3 LSQB plan depends on libstdc++ `unordered_map` iteration order | accident, not copied |
| Native times include about 10 % libcrypto checksum work; PROFILE timings are inflated | skews native-relative ratios slightly in native's disfavour |
| `planSubqueryIfNecessary` walks into expressions already in scope: a subquery under a `WITH` alias or inside a computed aggregate is planned again, uncorrelated, under a cross product nobody reads (`RETURN SUM(COUNT {...})`; `WITH p, EXISTS {...} AS c RETURN count(c)`) | wasted whole-table subquery; Ladybug4j stops at in-scope expressions (change 386), where the same walk also wrote a second mark into one slot (`CASE WHEN EXISTS` under an alias) |
| A named path in an `OPTIONAL MATCH` whose leg matches nothing is a non-null partial path: `MATCH (a:P) OPTIONAL MATCH p = (a)-[:K*1..2]->(b:P)` gives `p IS NULL` false and `size(nodes(p))` 1, and for a fixed leg `(a)-[:K]->(b:P)` even `length(p)` 1 and `size(nodes(p))` 2 over a relationship that does not exist; FinBench tcr3's `CASE WHEN p IS NULL THEN -1 ELSE length(p) END` returns null instead of -1 | to report | The path is null, and its length too, when a segment is missing (change 378) |

## Reproduction: SIP below a WITH top-k

Run with the released `lbug_cli` v0.22.1 on an empty database; native returns 30 rows, the correct
answer is 6.

```cypher
CREATE NODE TABLE P(id INT64, PRIMARY KEY(id));
CREATE NODE TABLE Q(id INT64, PRIMARY KEY(id));
CREATE REL TABLE LIKES(FROM P TO Q);
UNWIND range(0, 2499) AS i CREATE (:P {id: i});
UNWIND range(0, 39) AS i CREATE (:Q {id: i});
MATCH (p:P), (q:Q) WHERE p.id < 200 AND p.id % 5 = 0 AND q.id = (p.id / 5) % 40 CREATE (p)-[:LIKES]->(q);
CHECKPOINT;
MATCH (a:P) WITH a ORDER BY a.id LIMIT 30 MATCH (a)-[:LIKES]->(q:Q) RETURN a.id, q.id ORDER BY a.id;
```
