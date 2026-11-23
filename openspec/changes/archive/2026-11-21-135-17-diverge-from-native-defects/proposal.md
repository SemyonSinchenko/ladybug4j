# Proposal

Depends on: 135-15-relax-native-mimicking-requirements (design D1: native defects are not copied; each
divergence is recorded with the corpus intent `beyond-native`). Added by the maintainer on 2026-11-20
from an audit of pinned native edge cases and of the upstream commits after the tag
(`v0.22.1..main`, 220 commits, upstream `main` at `53a8f2aee`, 2026-11-19).

## Why

Several main-spec requirements pin native `v0.22.1` edge-case behavior that is a defect: inconsistent with
itself across positions, batch composition or neighbouring rows, contrary to IEEE or openCypher/GQL norms,
or already fixed upstream after the tag. Every repro below was run on the released `v0.22.1` binary.

## What Changes

Each item diverges from native, is recorded as `beyond-native` in its owning requirement (and in the binder
corpus where a binder outcome changes), and gets differential tests across every backend.

| # | Native `v0.22.1` | Ladybug4j after this change | Pinned today |
|---|---|---|---|
| D1 | `<` and `<=` are computed as `!(>=)` and `!(>)`, so a NaN operand makes them true; zone maps skip NaN in min/max, so `WHERE d < 0.0` returns a NaN row only when a neighbour lowers the chunk minimum | IEEE comparisons: every ordered comparison with a NaN operand is false, `<>` is true | scalar-engine:647 "Floating comparisons follow native NaN rules", query-specific-simd:515, `float-compare` fixtures |
| D2 | `GROUP BY` and `DISTINCT` make one group per NaN row (`RETURN DISTINCT` returns duplicates) | For grouping, `DISTINCT`, `COUNT(DISTINCT)` and `collect(DISTINCT)` every NaN is one value with one canonical hash; join equality stays IEEE | hash-aggregate:29 "Floating group keys", hash-table:44, scalar-engine:255, :278 |
| D3 | `ORDER BY` puts -0.0 before -inf and a computed `-nan` among the negatives | The total order of change 135.15 N2 (`Double.compare`: numeric, -0.0 before 0.0, every NaN after +inf); nulls keep their place | order-by:29 "Floating keys", :165, :210; `floating-native-facts.md:150-155` |
| D4 | `'abc' CONTAINS ''` is false (fixed upstream in `b786c7ea4`) | true (null operands stay null). A constant empty needle is decided once at bind time; a per-row needle tests its length inside the existing loop. Kept only if the string kernel JMH and the C2 shape of the loop are unchanged | byte-strings:80, scalar-engine:61, `string-kernel-manifest.json:120-123`, `oracle-contains.jsonl` |
| D5 | A 128-bit or decimal comparison with a mismatched exact type binds over `DOUBLE`, so `CAST(2^53+1 AS UINT128) = 2^53` is true | Exact comparison over the exact operands (a sign test and word compares, no slower than the `DOUBLE` casts); the result type stays `BOOL` | query-binding:1502 "Exact numeric common types" (comparisons only; arithmetic common types unchanged) |
| D6 | `WITH a AS k, a AS j RETURN k, j` returns the columns `j, j` | `k, j` | corpus `with-renamed-node-twice`; `with-clause-native-facts.md` |
| D7 | Simplifying `CASE WHEN true THEN 0 ELSE count(*) END`, `false AND count(*) > 0`, `true OR count(*) > 0` drops the aggregate (one row per input; fixed upstream in `7896b8c5d`, #1484) | Simplification keeps an expression whose removal would drop an aggregate | query-binding:452 (`ExpressionBinder.simplifyCase`/`simplifyBoolean`) |
| D8 | `list_append`, `list_prepend`, `list_distinct`, `list_concat` over `ARRAY` return the `ARRAY` type with the wrong length (fixed upstream in `52e341de1`, `0a65a7c7c`) | `LIST(child)`; `list_prepend` errors name `LIST_PREPEND` | `ListFunctionBinder.concat`/`append` |
| D9 | `RETURN 5.x` silently returns `5` | Fails as the other literal types do (`… has data type … but (NODE,REL,STRUCT,ANY) was expected`) | parser:297 "Literal property lookup" |
| D10 | `-CAST(1 AS UINT64)` wraps to 18446744073709551615 while `0 - 1` fails | Checked: negating a non-zero unsigned value fails with the subtraction's overflow error | scalar-engine:538 "Unsigned negation wraps", :701 |
| D11 | INT128_MIN arithmetic whose result is representable fails; a `DECIMAL` with precision above 18 never casts to `UINT128`; a float to integer cast checks the lower bound before rounding (`CAST(-128.4 AS INT8)` fails) | Exact results where the result is representable (errors become answers only) | scalar-engine:715, :752, :682 |
| D12 | `ACYCLIC` checks only `v1 … v(L-2)`: it returns `[1,2,3,2]` and `[1,2,3,2,3]`, which native's own `is_acyclic` rejects, the second reusing an edge | GQL `ACYCLIC`: no node appears twice in the path, its end nodes included | recursive-runtime:196, pipeline-runtime:830, `path-values-native-facts.md` |
| D13 | Decimal `+`/`-` never grow the integer digits (`CAST(9.5 AS DECIMAL(2,1)) + CAST(0.5 AS DECIMAL(2,1))` overflows), and an integer operand is cast to the decimal operand's type (`CAST(1.5 AS DECIMAL(4,2)) * 100` fails) | Decided by the maintainer (2026-11-20): `+`/`-` give one more integer digit, capped at precision 18 when both operands are `INT64`-backed (the physical type, and the speed, stay `INT64`; overflow at the cap stays a checked error); an integer operand is cast to `DECIMAL(d, 0)` with its own digit count `d`. Result types differ from native where the digit is added | scalar-engine:726, query-binding:1522, `exact-numeric-native-facts.md` §3 |
| D14 | `timestamp('2020-01-01 00:00:00+05')` ignores the offset for `TIMESTAMP` while `TIMESTAMP_SEC` and `TIMESTAMP_TZ` apply it | The offset is applied for every timestamp unit | query-binding:1562 "Offsets", `TimestampText` in `support-matrix.json`, `timestamp-native-facts.md` §3 |

Also:
- D1 makes statistics that skip NaN sound. Floating zone maps become possible; they are not part of this change.
- The upstream estimator fixes found by the audit (multi-table primary-key equality, LEFT/MARK/COUNT join floors,
  date and timestamp units in range estimates) change plans, not rows. They are adopted under change 135.15's
  relaxed estimate requirement when a later change touches the estimator; not here.

## Non-goals

Storage format (stays version 49); estimator changes; reporting upstream (the maintainer reports D1, D2, D3,
D5 and D12-D14).

## Capabilities

### Modified Capabilities
- `expression/scalar-engine`, `codegen/query-specific-simd`, `function/byte-strings` (D1, D4, D10, D11, D13)
- `processor/hash-aggregate`, `processor/hash-table`, `processor/order-by` (D2, D3)
- `binder/query-binding`, `parser/cypher` (D5, D6, D7, D8, D9, D13, D14)
- `graph/recursive-runtime`, `processor/pipeline-runtime` (D12)

## Impact

`expression`, `codegen`, `function`, `processor`, `binder`, `parser`, `graph`; binder corpus and fixture
manifests (outcomes marked `beyond-native`, regenerated by their generators); `support-matrix.json`.
