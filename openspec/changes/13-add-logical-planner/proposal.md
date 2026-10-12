# Proposal

## Why

A full reimplementation needs the same logical planning boundary as Ladybug. Directly lowering bound patterns to generated loops would mix graph semantics, access paths, factorization, and expression codegen and make future feature growth impractical.

## What Changes

- Mirror native planner structures: query graph, subquery graph, schema groups, logical plan/operator, scan, extend/packed extend, filter, projection, aggregate, distinct, order, limit, flatten, hash/intersect join, semi masker, index lookup, specialized count, and unsupported write operators.
- Build connected query graphs from bound node/relationship patterns, including repeated labels, shared variables, branches, reverse directions, and cycle equality such as benchmark query 30.
- Enumerate legal starting node scans and edge-extension orders for the benchmark graph shapes while retaining physical choice annotations rather than committing to storage code.
- Express implicit grouping, `COUNT(DISTINCT)`, result distinct, order/limit, and Boolean aggregate comparisons as explicit logical operators/expressions.
- Model factorization groups, dependencies, multiplicity, and required flatten points in logical schemas. An operator cannot consume a domain it has not declared.
- Represent index lookup, node scan, packed CSR extend, intersection, hash join, SIP, direct count/degree, and existence as alternatives selected later by optimizer/physical mapper.
- Define native-shaped placeholders for optional match, recursive paths, subqueries, unwind, union, table functions, DDL/DML, and write plans. Parser acceptance does not imply planner support.
- Add deterministic plan serialization/explain and stable operator/expression IDs independent of Java object identity.
- Test all 30 query graphs, disconnected/invalid patterns, branch/cycle variable binding, grouping schemas, factorization domains, and row-interpreter equivalence before optimization.

Acceptance requires complete unoptimized logical plans for all benchmark queries, including an explicit cycle constraint for query 30 and no storage or SIMD implementation decisions embedded in AST/bound nodes.

## Capabilities

### New Capabilities
- `planner/logical-query`: Native-shaped query graphs, logical operators, schemas, factorization domains, and physical alternatives for read queries.

### Modified Capabilities
None.

## Impact

Adds the semantic plan layer between binder and optimizer and preserves extension points for Ladybug operators not yet implemented.
