# Proposal

Draft stub (2026-12-26, overnight run 301-310, from the Bolt spike recorded in draft 313); the
maintainer places it in the order table.

Depends on: 313-add-bolt-protocol-plugin (the reason to want it), 320-add-numeric-function-library,
341-add-plugin-rewrite-functions (a possible home for rewrites).

## Why

Bolt drivers connect and run Ladybug Cypher fine. Tools, OGMs and user code written for Neo4j
fail on common Neo4j Cypher. The spike, through the Python driver against `fixture-db-multi`, saw
three kinds of failure:

- Functions that do not exist: `elementId`, `type`, `toInteger`, `toString`.
- Unimplemented native built-ins (`LBJ-function-unsupported-builtin`): `labels`, `keys`,
  `properties`, `collect`.
- Syntax that does not parse: map projection (`n {.name}`), list comprehension with `WHERE`,
  `CALL db.labels()`, `CALL dbms.components()`, `SHOW DATABASES`.

Some of these are native Ladybug built-ins the engine has not implemented yet (`collect`, `labels`,
`keys`, `properties`), so they are engine gaps independent of Bolt. Others are Neo4j dialect.

## What Changes (to decide)

- Implement the missing native built-ins first. They are native semantics, with native as the
  oracle.
- Decide whether Neo4j-only functions (`elementId`, `type`, `toInteger`, `toString` and similar)
  come as an opt-in function plugin on the function SPI, enabled per connection by the Bolt
  plugin, rather than in the default registry.
- Decide on Neo4j-only syntax (map projection, list comprehension with `WHERE`, `CALL db.*`):
  parser extensions are core changes, and procedures answered from the catalog belong to 313's
  connect-time stubs.
- Decide on column naming: `count(*)` is named `COUNT_STAR()` and `id(n)` is named `n._ID`, where
  Neo4j clients expect the query text.

## Non-goals

- Writes, Neo4j administration commands, APOC.

## Capabilities

To be named in the design.

## Impact

`function` (built-ins), possibly a new function plugin, `parser` if syntax is accepted.
