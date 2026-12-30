# Proposal: Add star properties, properties() and offset()

Status: draft stub, from the audit of upstream LadybugDB issues against ladybug4j (2026-12-30). Toy repros were run on a database built by native v0.22.1 and read by ladybug4j; not implemented; unplaced.

## Why

Features native supports that ladybug4j rejects deterministically:

- `n.*` star property lookup (#451, #136, #145): parser `STAR_PROPERTY_LOOKUP` unsupported;
- one-argument `properties(node | rel | struct)` (#831, #1818);
- `offset(id(n))` (#868);
- several statements in one string (#333) fail with `LBJ-client-internal`; should be a user error
  (or be supported);
- pattern comprehension (#548) fails with a misleading "Variable b is not in scope".

Already drafted elsewhere: subqueries in ORDER BY and lambdas (#1948, draft 379), random/setseed
(#1234, #1634, draft 370), runtime casts to STRING (#1583, #1311, draft 396).

## What Changes (candidate)

1. `n.*` binds to the property columns of n's tables; `properties()` returns a STRUCT; `offset()`
   reads the internal ID offset.
2. A user-facing error code for multi-statement input and for pattern comprehension.

## Scope

parser, binder, function. Small each.
