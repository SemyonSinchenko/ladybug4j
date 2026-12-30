# Proposal: Add a Neo4j Cypher semantics profile

Status: draft stub, from the maintainer's research request on a Neo4j Community analytical plugin (2026-12-30): a separate GPLv3 project that keeps Neo4j's topology as an in-memory CSR inside the Neo4j JVM and reads properties lazily from Neo4j's store through a ladybug4j storage provider. No Neo4j code reaches this repository; every change below is generic and must be used by a built-in. Not implemented; unplaced.

Depends on: 348-add-neo4j-cypher-compatibility (functions and syntax), 464-bind-nodes-with-several-labels.

## Why

348 covers Neo4j functions and syntax. Some semantics differ while the text is the same, so a Neo4j
client would get different rows without an error:

- `*` without a keyword is a walk here (`parser/cypher` line 93) and a trail (no repeated
  relationship) in Neo4j.
- No requirement found that keeps two relationship variables of one `MATCH` from binding the same
  relationship; Neo4j enforces relationship uniqueness per `MATCH` (undirected friend-of-friend
  and triangle patterns differ). To confirm with one test first.
- `(n:A:B)` (464).
- `shortestPath()`/`allShortestPaths()`, quantified path patterns, `SHORTEST k`.
- Ordering and comparison across mixed types (Neo4j has a global order; native fails or nulls).

## What Changes (candidate)

1. A per-connection semantics profile (`native` default, `neo4j`) chosen by the session (the Bolt
   plugin may set it); the binder and planner read it, no second implementation of any operation.
2. Under `neo4j`: trail default for `*`, relationship uniqueness per `MATCH` (a planner
   filter or an extend-level check, measured), `:A:B` conjunction, shortest-path syntax mapped to
   the existing shortest kinds, mixed-type ordering.
3. Oracle: the openCypher TCK (Apache-2.0) for the scenarios that apply to reads, plus small
   expected-value tests checked against Neo4j Community by hand; no Neo4j binary in `check`.

## Note from the lance-csr review (2026-12-30)

lance-csr #331 and #339: uniqueness checked by endpoint inequality drops valid matches over parallel
relationships (expected 2, returned 0 on a self-loop plus two parallel edges). Check uniqueness by
physical relationship identity. For hops that cannot be told apart (same table, no relationship
read, no filter), an exclude-the-endpoint check in the extend is enough and avoids materializing
relationship IDs. Edge-only `all`/`none` quantifiers pushed into `SHORTEST` under this profile are
draft 470.

## Scope

`parser`, `binder`, `planner`, `processor` (uniqueness), `main`/`bolt` (profile option).
