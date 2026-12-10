# Proposal

Depends on: 120 (query parameters), 153-add-unwind, 158-add-blob-uuid-and-json-types (the
parameter types it added).

Status: draft, written on the maintainer's request of 2026-12-10; proposed by change 153 (design
D2) as a missing dependency. The number is provisional until the maintainer places it in the order
table.

## Why

Change 120 added query parameters of scalar types only. `BoundValue` has no general list value, and
`ParameterValues.typeOf` and the client's `QueryParameters` reject lists with
`LBJ-main-client-parameter-types`. So `UNWIND $p` — the usual way to feed a batch of keys into a
query — fails for the parameter shape native users pass most often, and so do `x IN $list` and the
list functions over a parameter.

## What Changes

- A typed list parameter value: a `LIST` of `BOOL`, `INT64`, `DOUBLE` or `STRING` leaves at any
  depth, with null elements, typed as native's `lbug_value_create_list` types it (captured from the
  native library); other leaf types stay unsupported (design Non-Goals).
- The binder: `ParameterValues.typeOf` and constant folding over list values; the expression
  mapper's list constants (the route list literals already take).
- The Java client: `QueryParameters.withList(...)` and the matching `ClientSession` call, primitive
  in as the session facade requires.
- The Python package: a `list` or `tuple` value maps to a typed list parameter in
  `ladybug4j._bridge`; a mixed-type list fails with a people-facing message. Bridge stress tests as
  `AGENTS.md` requires for changes touching the bridge.
- `UNWIND $p`, `x IN $p` and list functions over a parameter, tested end to end against native
  values.

## Non-goals

Lists of other leaf types (dates, timestamps, decimals, `UUID`, `BLOB`); map, struct and node or
relationship parameter values.

## Capabilities

### Modified Capabilities
- `binder/query-binding`, `main/client-session`,
  `python/embedding`.

## Impact

`binder`, `processor`, `main`, `python`. Support matrix: `LBJ-main-client-parameter-types` and
`LBJ-binder-parameter-values` widen to lists.
