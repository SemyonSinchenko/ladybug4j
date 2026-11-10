# Spec Delta

## MODIFIED Requirements

### Requirement: Physical alternatives are annotations
The plan SHALL record, without choosing, which physical access forms are legal:
- node scan, or primary-key index lookup for a single-table primary-key equality with a literal or a query parameter;
- extension, or packed CSR extension;
- hash join, or intersection for cycle closure;
- semi-mask eligibility;
- direct count or existence for eligible aggregates.

AST and bound nodes MUST NOT carry these choices. The planner never chooses a form. When a later rewrite chooses one, the chosen operator or field replaces its candidate, and the candidate MUST NOT remain on that operator.

#### Scenario: Primary-key lookup candidate
- **WHEN** benchmark query 3 is planned
- **THEN** the scan of `post` is a node scan annotated with a primary-key lookup candidate for `post.ID = 962077547172`

#### Scenario: Non-key equality is not a lookup candidate
- **WHEN** benchmark query 6 is planned
- **THEN** `o.name = "Nova_Air"` produces no primary-key lookup candidate

#### Scenario: Existence candidate
- **WHEN** benchmark queries 21 through 30 are planned
- **THEN** each aggregate whose only consumer compares it with `> 0` is annotated as an existence candidate, and the plan still computes the full aggregate

#### Scenario: Chosen form replaces its candidate
- **WHEN** a test turns the `post` scan of benchmark query 3 into a chosen primary-key scan and keeps the lookup candidate on it
- **THEN** every checkpoint rejects the plan


#### Scenario: Parameter lookup candidate
- **WHEN** `MATCH (p:Post) WHERE p.ID = $id RETURN p.ID` is planned with `id` as an `INT64`
- **THEN** the scan of `p` is annotated with a primary-key lookup candidate whose key is the parameter, and the plan is the same for every `INT64` value of `id`

#### Scenario: Untyped null parameter lookup
- **WHEN** the same query is planned and executed with `id` as an untyped null
- **THEN** the parameter takes the key's type, the scan is annotated with the same lookup candidate, and the query returns no rows
