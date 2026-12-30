# Proposal: Bind nodes with several labels

Status: draft stub, from the maintainer's research request on a Neo4j Community analytical plugin (2026-12-30): a separate GPLv3 project that keeps Neo4j's topology as an in-memory CSR inside the Neo4j JVM and reads properties lazily from Neo4j's store through a ladybug4j storage provider. No Neo4j code reaches this repository; every change below is generic and must be used by a built-in. Not implemented; unplaced.

## Why

The catalog places a node in exactly one table, named by its label. Neo4j nodes (and Apache GraphAr
vertices with labels) carry a set of labels, possibly empty. A provider can map each distinct label
set to one table, but binding then needs the set semantics:

- `binder/query-binding` line 82: "several bind their union" — `(n:A:B)` means A or B here and A
  and B in Neo4j/openCypher.
- `label(x)`/`labels(x)` return the table name, not the list of labels.
- No label expressions (`:A|B`, `:A&B`, `:!A`, `:%`), no `WHERE n:A` label predicate over a
  bound node, no node without a label.

## What Changes (candidate)

1. Catalog: a node table may declare a label set; label resolution maps a label to every table
   whose set contains it.
2. Binder: a label conjunction intersects table sets, a disjunction unions them, negation
   complements; `n:A` on a bound node becomes a table-ID membership test; `labels(n)` returns
   the set as a list. Native single-label tables keep today's results.
3. Label pruning and statistics work over the label-set tables.
4. Decide with the maintainer whether `(n:A:B)` keeps native's union by default and gets the
   conjunction only under the dialect of 465 (native is the oracle for native databases).

## Note from the lance-csr review (2026-12-30)

lance-csr #324, #325 and #328 plan an `OPTIONAL MATCH`, a grouping `WITH` and a later `MATCH` that
re-bind a multi-label variable separately per label table (a union of branches), keeping
per-clause semantics and overlapping IDs across tables apart. Weigh the same distribution here
against binding the union once.

## Scope

`catalog`, `binder`, `planner` (pruning), `function` (labels), in-memory test sources.
