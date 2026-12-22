## MODIFIED Requirements

### Requirement: Zone-map predicate hints
The optimizer SHALL attach pushed predicates to node scans and extensions for every filter conjunct the column-predicate conversion accepts: a comparison of an operator's own property (without a cast) with a constant of its type in either operand order, and `IS NULL`/`IS NOT NULL`. A constant of its type is a literal (timestamp constants folded from `timestamp('…')` or string casts included) or a cast of a literal to the property's type that the binder left unfolded, such as `CAST(1000, INT128)` or `CAST(1000, DOUBLE)`; the physical mapper evaluates the cast through the cast definitions. Column predicates cover `INT64`, `DATE`, timestamp, `FLOAT`, `DOUBLE`, `INT128` and `DECIMAL` properties compared with a constant of their exact type and `STRING` equality; `INTERVAL` and `UINT128` properties get none. The filter applying each conjunct SHALL remain.

#### Scenario: Hint attached
- **WHEN** a query filtering `c.length > 100` is optimized
- **THEN** the scan of `c` carries the pushed predicate `c.length > 100`, and a filter still applies it

#### Scenario: Timestamp window on an extension
- **WHEN** `MATCH (a:Account)-[t:Transfer]->(:Account) WHERE t.ts >= timestamp('2024-06-01 00:00:00') AND t.ts < timestamp('2024-06-02 00:00:00') RETURN count(*)` is optimized
- **THEN** the extension carries both pushed predicates over `t.ts`, and filters still apply them

#### Scenario: No hint
- **WHEN** a filter compares two properties, uses `CONTAINS`, compares a `DATE` property with a `TIMESTAMP` constant, or compares `t.i > interval('1 day')` over an `INTERVAL` property
- **THEN** no pushed predicate is attached for it, and the filter applies the comparison

#### Scenario: A cast literal of the property's type
- **WHEN** `a.seq < 2000` over an `INT128` property, `a.seen < 1000` over a `DOUBLE` property, or `a.level < CAST(2000 AS DECIMAL(38, 3))` over a `DECIMAL(38, 3)` property is mapped
- **THEN** the scan carries one pushed predicate for it, and a filter still applies the comparison

#### Scenario: A cast of the property is no hint
- **WHEN** `a.balance > 100` compares a `DECIMAL(18, 2)` property through the binder's widening cast, or `a.risk < 5` an `INT32` property through its cast to `INT64`
- **THEN** no pushed predicate is attached for it
