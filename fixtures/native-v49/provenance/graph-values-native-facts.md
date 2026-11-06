# Node and relationship value facts at Ladybug v0.22.1

Source: the tag `v0.22.1` checkout (`.build-cache/src-v0.22.1`, `git describe` `v0.22.1`), the
committed `fixtures/native-v49/csr-scan/graph-values-db` built by
`python3 tools/generate-csr-scan-fixtures.py --database graph-values-db` with the released `lbug`
v0.22.1 (`lbug_cli-linux-x86_64.tar.gz`, asset SHA-256
`554b279fd8dbab84451761beff803590235436d424bfdc54c216e27005195050`, reported version `Lbug 0.22.1`),
and native Arrow schemas read through the released `liblbug` v0.22.1
(`liblbug-linux-x86_64.tar.gz`, asset SHA-256
`b8e793e85562e1078b4f61a50fec5e920869683368ebd47adfac389bbb1061f8`). The manifest entry
`graphValues` of `csr-scan/csr-scan-manifest.json` records every query, capture file and hash.
The database bytes are not reproducible across builds: native writes a per-database random ID into
page 0 and one later metadata page, so each rebuild changes `databaseSha256` while the normalized
captures and Arrow schemas stay identical. `*.raw.txt` captures also differ by their timing lines.

## Value shape

- A node value is a struct of `_ID INTERNAL_ID`, `_LABEL STRING`, then every projected property
  (`getNodeStructFields`, `src/binder/bind/bind_graph_pattern.cpp:325-334`).
- A relationship value is `_SRC`, `_DST` (`INTERNAL_ID`), `_LABEL` (`STRING`)
  (`getBaseRelStructFields`, `:314-320`), then every projected property (`getRelStructFields`,
  `:336-342`). A relationship table's first catalog property is `_ID`, so the field order is
  `_SRC`, `_DST`, `_LABEL`, `_ID`, then the declared properties. The `schema-node-rel` capture shows
  `r: +s{_SRC, _DST, _LABEL, _ID, since, w}`.
- The pattern evaluator evaluates `[_ID, label, properties]` for a node and
  `[src node ID, dst node ID, label, properties]` for a relationship
  (`src/processor/map/expression_mapper.cpp:190-224`), struct-packs them, and sets the value null
  exactly where the `_ID` field is null (`updateNullPattern`,
  `src/expression_evaluator/pattern_evaluator.cpp:15-30`).
- `_SRC`/`_DST` are the pattern's stored source and destination nodes, whatever direction the
  query writes: `rel-knows` and `rel-knows-reversed` capture identical rows, and so do
  `rel-likes-knows` and `rel-likes-knows-reversed`. An undirected pattern
  swaps them per row by its direction expression (`UndirectedRelExpressionEvaluator`,
  `pattern_evaluator.cpp:53-64`).
- A multi-label node unions the tables' properties by name in table order: `node-pq` over `P`
  (`id, name, age, born, score, tags`) and `Q` (`id, born, name, flag`) has fields `_ID, _LABEL, id,
  name, age, born, score, tags, flag`, and a row of one table prints only the properties it holds:
  a property its table does not store is null (native `INVALID_COLUMN_ID` scan columns). `P` and `Q`
  ids overlap in `1000..1039`, so `node-pq` rows that tie on `ORDER BY n.id` have no fixed order.
- A relationship value over groups with different properties (`rel-likes-knows`, `KNOWS(since, w)`
  and `LIKES(w, note)`) has fields `since, w, note` after the base fields; each row prints only the
  properties its group stores.

## Label

- `LabelFunction::rewriteFunc` (`src/function/pattern/label_function.cpp:84-140`) gives a STRING
  literal for a single-table pattern and `LABEL(_ID, list)` over a table-ID-indexed STRING list
  otherwise. Relationship-table OIDs of a group map to the group name: in `rel-likes` the two
  `LIKES` tables (OIDs 6 and 7, `P->Q` and `Q->P`) both print `_LABEL: LIKES`.

## Text

- Native shell text is `{_ID: 0:1, _LABEL: P, id: 1, name: p1, ...}` for a node and
  `(0:0)-{_LABEL: KNOWS, _ID: 4:0, since: 2010-02-01, w: 1}->(0:1)` for a relationship. Null
  properties are left out; base fields always print. A list prints as `[t0,]` with an empty null
  element, a Boolean as `True`/`False`. `-m csv` quotes the value as one field.
- The shell prints each result value through `Value::toString`
  (`src/common/types/value/value.cpp:603-687`). A node goes to `Value::nodeToString` (`:1122-1142`)
  and a relationship to `Value::relToString` (`:1144-1164`); both print each non-null field through
  the field's own `Value::toString`. Its `DOUBLE` and `FLOAT` cases (`:629-632`) and the integer
  cases (`:611-626`) call `TypeUtils::toString` (`src/include/common/type_utils.h:45-58`), which is
  `std::to_string(val)`, i.e. C `printf("%f")` with the `float` promoted to `double`: the exact
  binary value rounded half-even to six decimals, with no exponent form. The `node-s` and
  `rel-rated` captures show it: `1.5` prints `1.500000`, `1e23` prints
  `99999999999999991611392.000000`, the FLOAT `3.4028235e+38` prints
  `340282346638528859811704183484516925440.000000`, the FLOAT `16777217` prints `16777216.000000`,
  `5e-07` (stored just below one half of the sixth decimal) prints `0.000000`, `-4e-07` and `-0.0`
  print `-0.000000`, and infinities and NaNs print `inf`, `-inf`, `nan` and, for a NaN with its
  sign bit set, `-nan`. Unsigned integers print as unsigned decimals: UINT64
  `18446744073709551615`, UINT32 `4294967295`.
- `S` and `RATED` are created after every other table, so the earlier tables keep their table IDs
  (`S` is 11, `RATED` 12) and the earlier captures are byte-identical to the build without them.
  Native stores a DOUBLE or FLOAT chunk with ALP unless at least a quarter of its values are ALP
  exceptions (`GetFloatCompressionMetadata`, `src/storage/table/column_chunk_metadata.cpp:247-283`,
  `MAX_EXCEPTION_FACTOR = 4`); the `S` and `RATED` values are chosen so that each such column is
  stored uncompressed, which Ladybug4j decodes.

## Errors

- `MATCH (n:P) RETURN n ORDER BY n` fails with `Binder exception: Cannot order by n. Order by NODE
  is not supported.`, and `ORDER BY r` with `... Order by REL is not supported.`
  (`isOrderByKeyTypeSupported`, `src/binder/bind/bind_projection_clause.cpp:356-382`).
- `MATCH (n:P) RETURN min(n)` fails with `Binder exception: Function MIN did not receive correct
  arguments:` followed by the overload list with `Actual:   (NODE)`.

## Arrow

- `ArrowConverter::setArrowFormat` exports NODE and REL as plain structs
  (`src/common/arrow/arrow_converter.cpp:276-281`) without field metadata: every captured field has
  `hasMetadata: false`. INTERNAL_ID children are `+s{offset l, table l}`, nested STRING children
  `u`, INT32 `i`, DATE `tdD`, and a `STRING[]` property `+l` of `u`.
