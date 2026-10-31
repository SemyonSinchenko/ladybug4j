# Spec Delta

## ADDED Requirements

### Requirement: Reference interpreter key ordering
The logical plan interpreter SHALL order an order-by's rows with the key ordering and null placement of the `processor/order-by` capability: nulls after every value for an ascending key and before every value for a descending key, as native `v0.21.1` does. Tied rows SHALL keep their input order.

#### Scenario: Interpreter null placement
- **WHEN** the interpreter runs an order-by over rows with null and non-null keys, once ascending and once descending
- **THEN** the null rows come last in the ascending result and first in the descending result

#### Scenario: Interpreter ties are stable
- **WHEN** the interpreter runs an order-by over rows with equal keys
- **THEN** the tied rows keep their input order
