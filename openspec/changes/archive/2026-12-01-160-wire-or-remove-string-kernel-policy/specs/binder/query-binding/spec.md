## MODIFIED Requirements

### Requirement: Immutable typed constants
String literals SHALL bind to validated immutable UTF-8 constants interned by one binding-scoped constant pool; integer literals to `INT64` constants, to `INT128` constants when the value is outside the `INT64` range, or to `UINT128` constants when it is also outside the `INT128` range, as native `transformIntegerLiteral` does; decimal and exponent literals to `DOUBLE` constants holding the parser's value, as native `transformDoubleLiteral` does; `DATE` constants to their day count; timestamp constants to their count in the type's unit; `INTERVAL` constants to their months, days and microseconds; boolean and null literals to typed constants. An integer literal SHALL never take a narrower or unsigned type from its context, and a `DOUBLE` literal SHALL never become `FLOAT` or `DECIMAL` from its context; a constant cast to an integer, 128-bit, decimal, floating, `DATE`, timestamp or, from a string, `INTERVAL` type SHALL fold to a typed constant of that type. Literal unique names SHALL have the native `_<id>_<value>` form, with native's value text; the `<id>` follows "Expression identity and unique names" and need not equal the number native allocates.

#### Scenario: Unicode string constant
- **WHEN** a `WHERE` compares a property with a multibyte string literal
- **THEN** the bound constant holds the exact UTF-8 bytes and native hash, and no executable node holds a `String`

#### Scenario: Shared constant
- **WHEN** the same string literal occurs twice in one statement
- **THEN** both bound constants reference the same immutable pooled constant

#### Scenario: Integer literal beyond INT64
- **WHEN** `RETURN 9223372036854775808` and `RETURN -170141183460469231731687303715884105728` are bound
- **THEN** each item is an `INT128` constant holding the exact value, with the column name the binder corpus records and a unique name of the `_<id>_<value>` form with native's value text

#### Scenario: Integer literal beyond INT128
- **WHEN** `RETURN 170141183460469231731687303715884105728` and `RETURN 340282366920938463463374607431768211455` are bound
- **THEN** each item is a `UINT128` constant holding the exact value, with the column name the binder corpus records and a unique name of the `_<id>_<value>` form with native's value text

#### Scenario: Folded integer cast constant
- **WHEN** `RETURN CAST(200 AS UINT8) AS u` is bound
- **THEN** the item is a `UINT8` constant holding 200, with the column name `u`

#### Scenario: Double literals
- **WHEN** `RETURN 1.5, .5, 1e3, -2.5E-3, 1e400` is bound
- **THEN** each item is a `DOUBLE` constant holding the parser's value, the last one +inf, the column names equal the binder corpus captures, and each unique name has the `_<id>_<value>` form with native's value text

#### Scenario: Folded floating cast constant
- **WHEN** `RETURN CAST(1.5 AS FLOAT) AS f, CAST(2.5 AS INT8) AS i` is bound
- **THEN** the items are a `FLOAT` constant holding 1.5 and an `INT8` constant holding 2, with the column names `f` and `i`

#### Scenario: Folded decimal cast constant
- **WHEN** `RETURN CAST(1.375 AS DECIMAL(5, 2)) AS d, CAST(-7 AS DECIMAL(4, 1)) AS e` is bound
- **THEN** the items are a `DECIMAL(5, 2)` constant holding the scaled integer 138, rounded half away from zero, and a `DECIMAL(4, 1)` constant holding -70, with the column names `d` and `e`

#### Scenario: Folded timestamp cast constant
- **WHEN** `RETURN CAST(DATE('2020-01-02') AS TIMESTAMP_MS) AS t` is bound
- **THEN** the item is a `TIMESTAMP_MS` constant holding 1577923200000, with the column name `t`

#### Scenario: Folded interval constant
- **WHEN** `RETURN interval('1 day') AS a, CAST('2 hours' AS INTERVAL) AS b` is bound
- **THEN** both columns are typed `INTERVAL` constants holding (0, 1, 0) and (0, 0, 7200000000), and no row is evaluated to produce them
