# Proposal

Depends on: 113-add-node-and-rel-values, 111-add-variable-length-paths.

## Why

Change 111 runs variable-length patterns whose results do not materialize a path.
`RETURN p`, `nodes(p)`, `rels(p)` as values, and general predicates over them need the
native `RECURSIVE_REL` value. Natively that is a struct of node and relationship lists.
It needs STRUCT (change 112), LIST (change 109) and node and relationship values
(change 113).

## What Changes

- `RECURSIVE_REL` path values with the native struct-of-lists shape on the nested
  vectors of change 108.
- `nodes(p)`, `rels(p)`, `properties(nodes(p) | rels(p), 'x')`, `length(p)`, and the
  remaining native path functions at `v0.22.1`.
- Path tracking in recursive extend where the plan needs it, with the native
  path-property probe shape (`map_path_property_probe.cpp` at the tag).
- General quantifiers and list predicates over path elements, evaluated after
  enumeration exactly as native does. These are the forms the change 136 rewrite does
  not recognize, so the change 111 placeholder is lifted.
- Arrow export and the compact TUI rendering of path values.
- **Tests:**
  - path shapes for single and multiple relationship tables;
  - empty and length-1 paths;
  - nulls in properties;
  - `TRAIL` and `ACYCLIC` with values;
  - export round-trips;
  - native compatibility captures.

Scope details, fixed by the design (plan step, 2026-11-06):
- Quantifiers: the parser still rejects `ALL/ANY/NONE/SINGLE(x IN list WHERE …)`, and no
  later change in the order table owns them. This change adds them as native list
  quantifier functions over any admitted list, not only over path elements. Their
  predicates may use only expressions bound today; arithmetic (change 119) and
  parameters (change 120) arrive later.
- Graph values inside lists: `nodes(p)`, `rels(p)` and the path's own fields are
  LIST(NODE) and LIST(REL). Top-level lists of complete node or relationship values are
  admitted, as are elements taken from them and property access on such elements
  (native `STRUCT_EXTRACT`). `[n]`, `{a: n}`, `collect(n)` and graph values inside
  STRUCT, MAP or UNION keep their existing diagnostics.
- Named paths: `p = (a)-[e*l..u]->(b)`, the recursive variable `e`, fixed paths
  `p = (a)-[r]->(b)` and multi-segment paths, all over directed patterns. Recursive
  comprehension projection lists `(r, n | WHERE … | {r.x}, {n.y})` are lifted with them.
- Exclusions with stable diagnostics: path values over undirected patterns (as for
  relationship values in change 113, no per-step direction is recorded yet); comparison,
  DISTINCT, grouping and hash keys over path values, graph lists, or graph values that
  are not pattern variables; the one-argument `properties(n)`; `COST`; `START_NODE` and
  `END_NODE`.
- The contract edit this change needs is the one stated in Impact: only the RECURSIVE_REL
  row of `common.contract.Types` moves from NONE/`02` to QUERY/`114`, and only the
  Types.java line of `contract.sha256` is regenerated. The authorization is the Impact
  line of this maintainer-committed proposal (5d5abb0), read as for change 113; the
  operator confirms it at the plan gate.

## Non-goals

Shortest paths (change 144). Time-respecting rewrites of quantifiers (change 136).

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `binder/query-binding`, `processor/pipeline-runtime`, `main/arrow-export`,
  `python/tui`.
- Also, from the design: `parser/cypher` (quantifiers), `expression/scalar-engine`
  (path evaluator, path functions, quantifiers), `graph/recursive-runtime` (path
  elements at enumeration), `planner/logical-query` (path-property probe),
  `common/contract-surface` (RECURSIVE_REL row and admission), `python/cli` (text
  output).

## Impact

`parser`, `binder`, `function`, `expression`, `planner`, `processor`, `graph`,
`common`, `main`, `python`. Support-matrix: `RECURSIVE_REL` moves
from PLACEHOLDER to QUERY.
