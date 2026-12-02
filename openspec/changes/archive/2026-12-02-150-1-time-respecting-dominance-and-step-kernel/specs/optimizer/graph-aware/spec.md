# Spec Delta

## ADDED Requirements

### Requirement: Result form of a time-respecting extend
The optimizer SHALL mark a rewritten extend only when every consumer is insensitive to row multiplicity: a distinct projection, or an aggregate whose every function is `DISTINCT`, `min` or `max`. It SHALL mark it distinct-sources when nothing above reads its neighbour node or length, and distinct-endpoints otherwise. Every other extend SHALL stay unmarked.

#### Scenario: Class C forms are marked
- **WHEN** c01, c02 and c03 are explained
- **THEN** c01's `RECURSIVE_EXTEND` line shows `form=distinct-sources`, c03's shows `form=distinct-endpoints`, and c02's shows no form

#### Scenario: Row-counting consumers keep the walks
- **WHEN** a marked form is changed to `count(*)`, to `sum(b.id)`, or to a `LIMIT` below its `DISTINCT`
- **THEN** the extend is unmarked and the result equals enumerate-then-filter

### Requirement: Operators between an extend and its consumer
The result-form analysis SHALL look only through operators whose output, as a set of rows, depends only on their input as a set: filters, projections, node property reads, flattens, and inner and optional hash joins. Any other operator between the extend and the consumer, including `LIMIT` and `SKIP`, SHALL leave the extend unmarked.

#### Scenario: Endpoint property read through a filter
- **WHEN** c03 with an added `WHERE b.id > 5` is explained
- **THEN** its extend shows `form=distinct-endpoints` and the result equals enumerate-then-filter

#### Scenario: An unknown operator blocks the mark
- **WHEN** a `SKIP` or an `ORDER BY ... LIMIT` sits between a time-respecting extend and its `DISTINCT`
- **THEN** the extend is unmarked
