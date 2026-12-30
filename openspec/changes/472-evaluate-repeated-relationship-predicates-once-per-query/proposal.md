# Proposal: Evaluate repeated relationship predicates once per query

Status: draft stub, from the review of lance-csr issues and pull requests #324-#358 (2026-12-27..30), filed after the maintainer shared the benchmark results with that project. Not implemented; unplaced. Upstream idea: lance-csr #344 (two hops over the same table and filter scanned and masked twice).
Needs a measurement before a design; may be closed if it does not pay.

## Why

Owned extend predicates are evaluated per expanded edge. The same edge is evaluated again when:

- two extensions of one query read the same relationship table with the same predicate
  (`(a)-[t1:T]->(b)-[t2:T]->(c) WHERE t1.amount ... AND t2.amount ...`, custom/temporal a14, b01, b02);
- the second hop of a multi-hop pattern reaches each edge once per arrival (in-degree times);
- a recursive extension revisits edges across sources.

## What Changes (candidate)

1. Measure first (AWS, attribution with the scan metrics): predicate evaluations per distinct edge
   and the share of extend time spent in predicates for a14, b01, b02 and a 3-hop recursive query.
2. If it pays: a per-execution bitmap over CSR positions per `(relationship table, direction,
   canonical predicate)`, built lazily per node group by the first extension that evaluates it and
   read by the others; governed memory, region-scoped, never published; chosen from measured
   revisit counts per the kernel-decision rule.

## Scope

`processor`/`graph` (extend), `optimizer` (sharing key). Measurement first.
