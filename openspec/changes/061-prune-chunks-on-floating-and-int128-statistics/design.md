# Design

## Context

Zone maps pruned only integer-form columns: `Column.Segment.skippableBy` narrowed the stored bounds to a boxed
`Long` and `ColumnPredicate.checkZoneMap(Long, Long)` compared them with a `long` constant; every other form
returned "not skippable". 038 verified the native statistics of the other forms from the committed fixtures
(`fixtures/native-v49/provenance/floating-native-facts.md` section 8, `exact-numeric-native-facts.md` section 9):
a `FLOAT`/`DOUBLE` segment stores the minimum and maximum of its non-null, non-NaN values as doubles in the low
word of its bounds whatever the codec (NaN when it holds only NaN, zeros when it holds only nulls); an `INT128`
segment (and so a `DECIMAL` of precision above 18) stores its real 16-byte bounds; `UINT128` and `STRING` bounds
are placeholders.

The physical mapper built no hint for a `DOUBLE` comparison either: the binder leaves `a.seen < 1000` as
`a.seen < CAST(1000, DOUBLE)` and `a.seq < 2000` over an `INT128` property as `a.seq < CAST(2000, INT128)`, and the
mapper accepted only a bare literal.

## Goals / Non-Goals

Goals: prune on floating, `INT128` and `DECIMAL` statistics with the engine's comparison semantics; give the
mechanism a workload. Non-goals: comparisons where the binder casts the property (`DECIMAL(18, 2)` against an
integer, `INT32` against an `INT64` literal), left to draft 088; `UINT128` (placeholder bounds); changing binder
folding.

## Decisions

### D1. Workload: load-order columns in scenario-medium

Three columns are appended to `Account` in `benchmark/harness/scenario/generate.py`, each increasing with the
account number plus a jitter below one step (`(account * 7919) % 1000`), so a segment's bounds cover a narrow range
and a range predicate keeps whole node groups or none:

| column | type | value |
| --- | --- | --- |
| `seen` | `DOUBLE` | `(account * 500 + jitter / 2) / 1000` |
| `seq` | `INT128` | `account * 10^20 + jitter` |
| `level` | `DECIMAL(38, 3)` | `(account * 1000 + jitter) / 1000` |

Four probes, each `RETURN count(*), sum(a.p1)` so the scan decodes a column the predicate does not read:
`node-zone-double-1e-3` (`a.seen < 1000.0`, 2,000 of 2,000,000 rows), `node-zone-double-5e-1`
(`a.seen >= 500000.0`, half), `node-zone-int128-1e-3` (`a.seq < 200000000000000000000000`, 2,000 rows) and
`node-zone-decimal-1e-3` (`a.level < CAST(2000 AS DECIMAL(38, 3))`, 2,000 rows). `Transfer` is unchanged; the
`Account` CSV, the database and the query and mechanism pins are regenerated (`datasets.py pin-scenario`).

### D2. One predicate, three domains, the engine's comparison semantics

`ColumnPredicate` carries a `Domain`: `INTEGER` (a `long` constant, as before), `FLOATING` (a `double` constant)
or `WIDE` (a signed 128-bit constant in two words). `Column.Segment.skippableBy` switches on the column's
physical form, exhaustively, and asks the predicate set with primitive bounds; a predicate of another domain never
skips. The check allocates nothing; before, it boxed two `Long`s per segment per batch.

Floating pruning follows IEEE comparison, which the engine evaluates, and not native's pruning:

- a NaN constant or a NaN bound never skips (a segment of only NaN stores NaN bounds and NaN fails every
  comparison but `<>`, which itself never skips);
- `<>` never skips (a NaN row passes it, and the bounds exclude NaN);
- `-0.0` and `0.0` compare equal because the primitive `double` comparisons treat them so;
- a segment of only nulls stores zero bounds; its null count skips it under any comparison, as for integers.

Merged bounds (`Column.zoneMapProvesIrrelevant`) take the minimum and maximum over the segments with NaN
propagated, so a NaN segment makes the merged check pass.

`WIDE` compares two's-complement 128-bit values (signed high word, unsigned low word) and applies only to a signed
`WIDE` column; `UINT128` never skips (placeholder bounds). A `DECIMAL` constant pushes as its unscaled value: `WIDE`
for precision above 18, `INTEGER` otherwise.

### D3. Constants: a literal, or a binder-left cast of a literal to the property's type

`PredicateForms.isConstantOfType` accepts a literal, or a `CAST` call whose single child is a literal and whose
result type equals the property's type. The mapper evaluates it with the binder's `ConstantFolder` (now public,
with its support entry `LBJ-binder-constant-folder`), so the constant is the value the filter compares, through the
same cast definitions, and pushes nothing if evaluation fails. A cast to another type (`n.balance = CAST(12.5 AS
DECIMAL(18, 2))` matches only because the types are equal) or a cast of the property pushes nothing. The binder is
not changed: it folds an explicit `CAST(literal AS T)` already, and folding its own implicit casts would change
expression unique names that native parity pins.

`ZoneMapHintMappingTest` pins the hints: `WIDE` for `n.seq < 2000` and a negative 25-digit literal, `FLOATING` for
`n.seen < 1000` and `1000.5 > n.seen` (operator flipped), `n.f <= CAST(1.5 AS FLOAT)`, `WIDE` 2,000,000 for
`n.level < CAST(2000 AS DECIMAL(38, 3))`, `INTEGER` 1,250 for `n.balance = CAST(12.5 AS DECIMAL(18, 2))`, and none
for `n.balance > 100`, `n.risk < 5`, `n.u > 5` (`UINT128`) and `n.seen < n.f`.

### D4. Plans and gate

Explain of the 48 LDBC regression queries and shapes over SF0.1 is identical between the tree before the change and
this one (none of them compares a floating, `INT128` or `DECIMAL` property with a literal); the LSQB queries
compare no property with a constant. The integer path changed only in its primitive check, so
`gate-061-ldbc-sf1` measures the LDBC queries that carry a pushed predicate (date windows and ID lookups).

`gate-061-floating-and-wide-zone-maps` (MATRIX-061): head against the tree before the change on scenario-medium,
interpreted at 1 and 8 workers and eager at 1 worker, a noise twin at 1 worker, native at 1 and 8 workers, 4 rounds.

Results: see "Gate results" below.

## Risks / Trade-offs

- A wrong skip drops rows silently. The fixture tests run every comparison against every column of the committed
  `floats-db` and `exact-db` fixtures and assert that a skipped segment holds no row the comparison accepts, and the
  randomized property tests do the same for synthetic bounds including NaN, infinities and both zeros. A mutation
  (off-by-one in `>=`, dropping the signed guard) fails all three fixture tests.
- The scan still filters every row of a kept segment, so a skip is only an optimisation; a missed skip costs time
  only.
