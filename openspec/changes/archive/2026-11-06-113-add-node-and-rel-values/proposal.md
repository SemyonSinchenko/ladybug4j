# Proposal

Depends on: 112-add-struct-map-union-types.

## Why

`RETURN n` and `RETURN r` fail today, because NODE and REL are placeholder types. Whole
node and relationship values are the most common Cypher projection after properties.
Natively they are STRUCT-shaped values (internal ID, label and properties), which nested
vectors (change 108) and STRUCT (change 112) now support.

## What Changes

- Binding of node and relationship variables as values: `RETURN n`, `RETURN r`, and
  `collect(n)` where list aggregation exists. Each value has the native struct shape and
  field order: `_ID`, `_LABEL`, the properties, and for relationships `_SRC`/`_DST`.
- For multi-label variables, property columns are unioned with nulls exactly as native
  does, verified at the pinned tag.
- Planning projects only the properties the value needs. The value is assembled in a
  STRUCT vector without per-row objects.
- Comparison, DISTINCT, grouping and ORDER BY over node and relationship values follow
  native semantics (by internal ID where native does so).
- Arrow export uses the nested export from change 108. The Python and TUI rendering of
  such values is a compact single-cell form.
- `RECURSIVE_REL` (path) values are out of scope; they arrive with change 114.
- **Tests:** single-label and multi-label variables, nulls from missing properties,
  DISTINCT and ORDER BY on values, export round-trips, plus compatibility captures of
  native result shapes.

Scope details, fixed by the design (lead reading recorded on 2026-11-06, plan step):
- The struct field order verified at `v0.22.1` is `_ID`, `_LABEL`, properties for a node,
  and `_SRC`, `_DST`, `_LABEL`, `_ID`, properties for a relationship (`_ID` is the first
  catalog property of a relationship table). The bullet above lists the fields, not their order.
- The contract edit this change needs is the one stated in Impact: only the NODE and REL
  rows of `common.contract.Types` move from NONE/`02` to QUERY/`113`, and only the Types.java
  line of `contract.sha256` is regenerated. RECURSIVE_REL and every other human-owned file
  stay byte-identical. The authorization is the Impact line of this maintainer-committed
  proposal (5d5abb0); the plan's finding P1 asks the operator to confirm it at the gate.
- `collect(n)`: no list aggregation (`COLLECT`) exists yet, so it stays the unsupported-builtin
  diagnostic. NODE and REL values nested inside LIST, STRUCT, MAP or UNION (`[n]`, `{a: n}`)
  stay unsupported with them.
- Values of undirected relationship patterns (`(a)-[r]-(b) RETURN r`) stay unsupported:
  native orders `_SRC`/`_DST` by a per-row direction flag that the Ladybug4j extend does not
  produce yet.
- Comparisons and `COUNT` over node and relationship values already bind as native's
  internal-ID rewrite and stay so. ORDER BY and MIN/MAX over them keep native's errors.
  DISTINCT and grouping key on the internal ID and carry the value as a payload.
- `label()`/`labels()` stay unsupported as user functions; the `_LABEL` field uses the same
  LABEL operation that native's rewrite produces.

## Non-goals

Path values (change 114); the `nodes()`/`rels()`/`properties()` functions beyond what
native requires for these shapes. Also: `COLLECT`, graph values inside other nested
values, undirected relationship values, `label()`/`labels()`, casts that a multi-label
property would need (a property whose tables declare different types), and properties whose
type is not readable today (for example TIMESTAMP or SERIAL) inside a value.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `common/contract-surface`: approved NODE/REL rows and top-level graph value admission.
- `binder/query-binding`: complete node and relationship value types, label binding, and
  the native comparison, key and ordering rules for them.
- `planner/logical-query`: whole-value property collection and payload keys for values.
- `expression/scalar-engine`: the node/rel pattern evaluator family.
- `processor/hash-aggregate`: values carried as payloads of internal-ID keys.
- `main/arrow-export`: NODE and REL export.
- `python/tui` and `python/cli`: compact single-cell rendering.

## Impact

`common`, `binder`, `planner`, `function`, `expression`, `processor`, `main`, `python`,
plus a committed native fixture. Support-matrix: NODE and REL move from PLACEHOLDER to QUERY.
