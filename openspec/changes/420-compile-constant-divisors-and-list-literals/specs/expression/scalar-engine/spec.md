## ADDED Requirements

### Requirement: Constant divisors that cannot fail
An integer `/` or `%` (`INT8` to `UINT64`, `SERIAL`) whose divisor is a non-null constant other than 0 and -1, directly or under integer casts, SHALL count as error-free wherever the engine asks whether an expression may raise: an `AND` or `OR` over it MAY evaluate it densely on every tier, and it does not make its conjunct one that may raise. Its dividend and the casts keep their own error behaviour. A zero, minus-one, null, column, parameter, `INT128` or non-integer divisor SHALL keep the division fallible.

#### Scenario: A remainder by a constant evaluates densely
- **WHEN** `MATCH (p:Person) WHERE (p.id > 100 AND p.id % 3 = 0) OR p.id % 7 = 2 RETURN count(*)` runs interpreted and with eager code generation
- **THEN** the `AND` and `OR` evaluate both operands densely, the region compiles, and the count equals the definition's

#### Scenario: A zero divisor keeps the short-circuit
- **WHEN** `MATCH (p:Person) WHERE p.id < 0 AND p.id % 0 = 1 RETURN count(*)` and the same query with `p.id > 5` run on every tier
- **THEN** the first returns 0 without an error, and the second fails with `Modulo by zero.`

#### Scenario: Only safe constants count
- **WHEN** a remainder's divisor is the constant 0, -1 or null, a column, a parameter, or an integer constant under a narrowing cast
- **THEN** the remainder may raise, and so does a remainder by a safe constant whose dividend may raise
