# Proposal

Draft stub from change 075 (2026-12-22); the maintainer places it in the order table.

Depends on: 075-count-neighbours-per-group-from-list-lengths (design D1, D4).

## Why

075 counts neighbours per group from adjacency list lengths and carries each bound node's degree as the
multiplicity of a one-row batch. On LDBC-shaped SF1 bi03 (AWS c7i host A, C1E/C6 off, warm, 4 rounds, one session)
that took 11.59 ms to 4.85 ms at 1 worker (native 4.01 ms) and 5.15 ms to 2.70 ms at 4 workers (native 1.80 ms). JFR
morsel events of the rule-on run at 1 worker show the remaining cost per batch, not per edge. The degree-mode scan
takes 0.78 ms for 9,892 bound persons, the projection above it 0.87 ms for the 9,892 one-row batches, and the
aggregate scan 0.47 ms for 9,343 groups.

## What Changes

- Candidate: the degree as an `INT64` column of a full batch of bound nodes, with `count(*)` rewritten to
  `sum(degree)` (and `count`, `sum` and `avg` of bound-side values weighted by it). This is the form 075 D1 set
  aside because it needs an expression rewrite and covers fewer aggregates.
- An upper bound first: bi03 with the batch of 2,048 bound nodes and a degree column, against 075's one batch per
  node.
- Gate: bi03 and the 075 controls at 1 and 4 workers, native, rule off, 075's form, noise cell, four forks.

## Impact

optimizer (degree counts rule, aggregate rewrite), processor (relationship scan degree mode, aggregate inputs).
