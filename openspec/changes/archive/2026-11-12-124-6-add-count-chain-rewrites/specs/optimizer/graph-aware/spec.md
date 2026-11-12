# Spec Delta

## MODIFIED Requirements

### Requirement: Direct relationship count
The optimizer SHALL rewrite a keyless aggregate with one non-distinct `COUNT(*)` or count of the relationship ID, over an extension in one direction from a node scan with no properties, with no filter, into the native `COUNT_REL_TABLE` operator. The relationship must have one label. As native does, it SHALL rewrite a keyless `COUNT(*)` over a filter-free linear chain of single-label extensions into `COUNT_EXTEND_CHAIN`, and the LSQB q9 anti-edge shape into `COUNT_ANTI_EDGE_CHAIN`.

#### Scenario: Direct count
- **WHEN** `MATCH (a:Person)-[k:knows]->(b:Person) RETURN COUNT(*)` is optimized
- **THEN** the plan root's input is a `COUNT_REL_TABLE` for `knows`, and the interpreter returns the edge count

#### Scenario: Filtered count is not rewritten
- **WHEN** the same statement has a filter on `a`
- **THEN** no `COUNT_REL_TABLE` is created

#### Scenario: Anti-edge chain
- **WHEN** an LSQB q9-shaped query, a two-hop chain with a negated closing edge, an internal-ID inequality and a further hop under `COUNT(*)`, is optimized
- **THEN** the plan root's input is a `COUNT_ANTI_EDGE_CHAIN`, and the count equals the hand count of the test graph

#### Scenario: Anti-edge chain stays a mark join
- **WHEN** the same q9-shaped query also filters a property of the further hop's node
- **THEN** the plan keeps its mark join and `NOT` filter, and the trace names the filter as the condition that declined the anti-edge chain rewrite

#### Scenario: Extend chain
- **WHEN** an LSQB q1-shaped `COUNT(*)` over a chain of seven single-label hops without filters is optimized
- **THEN** the plan root's input is a `COUNT_EXTEND_CHAIN`, the count equals the hand count of the test graph, and no operator enumerates paths

#### Scenario: Filtered chain is not rewritten
- **WHEN** the same chain has a filter on an intermediate node's property
- **THEN** no `COUNT_EXTEND_CHAIN` is created, and the trace names the filter as the declined condition

#### Scenario: Anti-edge chain over a self-loop
- **WHEN** the LSQB q9-shaped query runs over a graph where the negated relationship has a self-loop on a node that closes a two-hop chain at both ends
- **THEN** the count equals the count of the same query planned without the rewrite, so the tuples with equal ends are subtracted once
