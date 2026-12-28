## MODIFIED Requirements

### Requirement: Pass trace
Each optimization SHALL produce a deterministic trace listing every pass and configured rule in order with its status (implemented, partial, placeholder; built-in opt-in or user rule), whether it changed the plan (it returned a different root), and one reason line per decision taken or declined. A placeholder returns its input unchanged, is used only where skipping preserves results, and is listed by native name in the optimizer support output.

#### Scenario: Unchanged pass
- **WHEN** a pass whose rules match nothing runs
- **THEN** it returns the same root object and the trace reports it as unchanged

#### Scenario: Decision reasons
- **WHEN** a query with a primary-key equality and hash joins is optimized
- **THEN** the trace records the primary-key scan choice with its index mode, and each SIP decision with its direction or the rule that declined it

#### Scenario: Deterministic trace
- **WHEN** a query is optimized repeatedly and concurrently with equal statistics
- **THEN** every result has identical explain text, estimates and trace

#### Scenario: Placeholders listed
- **WHEN** the optimizer support entries are read
- **THEN** each native pass has exactly one entry, marked implemented, partial or placeholder as the trace reports it, a partial entry lists its placeholder sub-rules, the placeholders include the unwind, foreign-join and order-by pushdown passes, and the group-key predicate, correlated-subquery and aggregate-key dependency passes are implemented

#### Scenario: Placeholder preserves results and user rules are listed
- **WHEN** a plan is optimized with every placeholder pass, and a query with one user rule registered
- **THEN** the interpreter returns the reference result, and the trace lists the user rule at its placement with its reason lines

## ADDED Requirements

### Requirement: Aggregate key dependency
The native pass `AggKeyDependencyOptimizer` SHALL, bottom-up, carry as payloads the keys of an aggregate or distinct that its other keys determine: a property, node or relationship value of a variable whose internal ID, or whose primary key of a single-table property, is a key; and a `COLLECT` result whose building aggregate's remaining keys are all keys that stay keys or properties of such variables. A key SHALL move only when it shares its factorization group with a key determining it. Identifying keys, keys of a distinct whose keys are the result columns, and every other key SHALL stay keys. Rows SHALL equal those without the pass; the trace SHALL name the carried keys. Divergence from native: the primary key of a property bound to several tables does not identify its variable, since tables may share key values.

#### Scenario: Dependent keys carried
- **WHEN** `RETURN a.id, a.name, a.age, count(*)`, `WITH DISTINCT a.name AS n, a.id AS i`, `WITH DISTINCT b`, and a collect `bs` grouped by `a` followed by an optional match deduplicating its outer rows, run over names that repeat across nodes, in every execution tier with one and four workers
- **THEN** each plan carries the dependent keys as payloads, and the rows equal those of the plan without the pass

#### Scenario: Keys that do not determine stay keys
- **WHEN** `MATCH (n) RETURN n.id, n.name, count(*)` runs over two tables sharing `id` values, and `RETURN a.name, b.name, count(*)` and `RETURN DISTINCT a.name, a.id` run
- **THEN** no key becomes a payload and the rows equal those of the plan without the pass
