# Proposal: Cast properties per table in multi-table scans

Status: draft stub, from change 450 (2026-12-31); not implemented; unplaced.

## Why

A multi-table node scan decodes every table's column into one shared vector and casts none. When
the tables store a property with different physical types, such as an INT32 `id` in one node table
and INT64 in the others, `MATCH (n) RETURN count(*), sum(n.id)` cannot run. Change 450 turned the
mapping-time `IllegalStateException` into the stable `LBJ-processor-scan-node-table` unsupported
diagnostic. Native `v0.22.1` casts each table's column to the combined type and answers (`sum` 10
on its toy database).

Native does not narrow an unlabeled neighbour to the relationship's endpoint tables either
(`MATCH (a:A)-[:E]->(b) RETURN label(b)` names the column `LABEL(b._ID,[A,C])`); Ladybug4j's
neighbour scan already reads only the tables the extension reaches, so `b.id` works there unless
two reached tables differ.

## What Changes (candidate)

1. A table whose column decodes to another layout than the combined type's decodes into a
   per-worker scratch vector of its own layout, and a cast kernel (from the one kernel definition)
   writes the shared vector; pushed predicates and zone maps keep comparing in the table's own type.
2. The same for multi-table relationship property scans and the recursive build scans.
3. Allocation-budget and differential tests; a JMH smoke of the cast against a single-table scan.
