# Path value facts at Ladybug v0.22.1

Source: the tag `v0.22.1` checkout (`ladybug/`, `git describe` `v0.22.1`), the committed
`fixtures/native-v49/csr-scan/graph-values-db` built by
`python3 tools/generate-csr-scan-fixtures.py --database graph-values-db` with the released `lbug`
v0.22.1 (`lbug_cli-linux-x86_64.tar.gz`, asset SHA-256
`554b279fd8dbab84451761beff803590235436d424bfdc54c216e27005195050`, reported version `Lbug 0.22.1`),
and native Arrow schemas read through the released `liblbug` v0.22.1
(`liblbug-linux-x86_64.tar.gz`, asset SHA-256
`b8e793e85562e1078b4f61a50fec5e920869683368ebd47adfac389bbb1061f8`). The manifest entry
`graphValues` of `csr-scan/csr-scan-manifest.json` records every query, capture file and hash;
the `path-*` captures, the `order-by-path` and `properties-unknown` refusals and the `schema-path`
Arrow schema were added by change 114. The schema is the change-113 schema, so the earlier captures
stay identical after normalization; the database bytes change on every build (see
`graph-values-native-facts.md`).

## Shape

- A path is a `RECURSIVE_REL` struct of `_NODES` then `_RELS`, each a list of node or relationship
  structs (`getRecursiveRelLogicalType`, `src/binder/bind/bind_graph_pattern.cpp:98-106`). The
  `schema-path` capture exports it as `+s{_NODES: +l{l: +s{...}}, _RELS: +l{l: +s{...}}}` with no
  field metadata; the list child field is named `l`, and `nodes(p)` exports as `+l{l: +s{...}}`.
- The path's node fields are the union by exact name, in first-seen order, of every node value's
  fields and every recursive relationship's intermediate node fields; relationship fields likewise
  (`createPath`, `bind_graph_pattern.cpp:108-146`). `path-likes` over `P` and `Q` prints `Q`
  elements with `id, name, born, flag`, in the field order `_ID, _LABEL, id, name, age, born, score,
  tags, flag`.
- A recursive relationship's intermediate node type covers every source and destination node table
  of its relationship tables (`createRecursiveQueryRel`, `:456-486`); its relationship type adds
  `_ID` after the base fields (`:511-513`).
- Comprehension projection lists keep only the base fields and the listed properties:
  `path-projection-lists` with `| {r.w}, {}` prints nodes as `{_ID, _LABEL}` and relationships as
  `{_LABEL, _ID, w}` around their endpoints.

## Elements

- A recursive relationship variable holds the intermediate nodes only: `path-recursive-rel` over
  `KNOWS*1..1` has `nodes(e)` = `[]` and `size(rels(e))` = 1 on every row.
- A named path is `[a] + e._NODES + [b]` with the relationships in order
  (`src/expression_evaluator/path_evaluator.cpp:102-185`): `path-knows` and `path-likes`.
- A zero-length recursive path holds only its first node: `path-knows-zero` prints
  `{_NODES: [{_ID: 0:0, ...}], _RELS: []}` for the length-0 row (`path_evaluator.cpp:91, 120-128`).
- In a path of several segments every endpoint node is written, so a zero-length recursive segment
  repeats its endpoint: `path-two-segments` row `0,1000,1000,1` prints `_NODES` as `[P 0, Q 1000,
  Q 1000]`.
- Elements are listed left to right in the pattern; `_SRC`/`_DST` are the stored endpoints:
  `path-backward` over `(b)<-[e:LIKES*2..2]-(a:P)` lists first the relationship adjacent to `b`,
  each with its stored direction, e.g. `[(1:0)->(0:0), (0:0)->(1:0)]` for `a = b = 0`
  (`flipPath`, `src/planner/plan/append_extend.cpp:156`; `writePathBwd`,
  `src/function/gds/output_writer.cpp:337-385`).
- A relationship element's `_LABEL` is its group's name and `_ID` names its own table: `LIKES`
  elements carry table 6 (`P->Q`) or 7 (`Q->P`), `KNOWS` elements table 4.
- Semantics restrict the enumerated walks: every `path-likes-trail` row has `is_trail(p)` true. The
  ACYCLIC rule keeps no two of `v0 … v(L-2)` equal and never compares the last two nodes, so
  `is_acyclic(p)`, which compares every node, is false on the `path-likes-acyclic` rows whose last
  node repeats an earlier one: `0,0,2` (`P0 -> Q0 -> P0`) and `0,1000,3`
  (`P0 -> Q0 -> P0 -> Q0`, which also repeats relationship `6:0`, so `is_trail(p)` is false).
- Ladybug4j diverges here (change 135.17, D12, beyond native): its ACYCLIC is GQL's, so no node
  appears twice in the path, the source and the destination included, and a self-loop is never
  an ACYCLIC path. It returns exactly the `path-likes-acyclic` rows whose `is_acyclic(p)` is
  true, which drops `0,0,2` and `0,1000,3`. The capture stays native evidence;
  `GraphValueCompatibilityTest` derives the expected rows from it. Likewise the pipeline oracle
  entry `rec-acyclic-1-3` stays native's count, which equals the walk count `rec-walk-1-3`, and
  `NativeOracleTest` compares the ACYCLIC count with the count of the walks whose `is_acyclic(p)`
  is true.

## Functions and quantifiers

- `nodes`, `rels` and `relationships` render as `NODES(p)` and `RELS(p)` (`RELATIONSHIPS` reuses the
  `RELS` set); `properties(rels(p), 'w')` lists each element's field with nulls kept
  (`path-functions`).
- `properties(nodes(p), 'nope')` fails with `Binder exception: Invalid property name: nope.`
  (`properties-unknown`).
- `ORDER BY p` fails with `Binder exception: Cannot order by p. Order by RECURSIVE_REL is not
  supported.` (`order-by-path`).
- The quantifiers render as `ALL`, `ANY`, `None` and `Single` (`path-quantifiers`), count only
  valid true predicates, and filter enumerated paths (`path-quantifier-filter`).
- `length(p)` of a single recursive segment renders as `+(0,._LENGTH)`, and `length(e)` of a
  recursive relationship as `e._LENGTH`.
- Text output omits null fields of an element struct and joins list items with `,` without a space.
