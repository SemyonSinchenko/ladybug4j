# Spec Delta

## MODIFIED Requirements

### Requirement: Unsupported syntax fails with source location
Input the grammar accepts but whose construct is not yet transformed (a `PLACEHOLDER` or excluded `PARTIAL` support entry) SHALL fail with the stable unsupported-feature diagnostic naming a parser feature identifier and the exact source span of the unsupported construct. Writes, DDL, transactions, and other non-query statements MUST NOT be reinterpreted, dropped, or partially parsed.

#### Scenario: Write clause is not ignored
- **WHEN** `MATCH (a:Person) SET a.x = 1 RETURN a` is parsed
- **THEN** parsing fails with the unsupported-feature diagnostic for updating clauses and the span of `SET a.x = 1`

#### Scenario: Unsupported statement kind
- **WHEN** `CREATE NODE TABLE T(id INT64, PRIMARY KEY(id))`, `BEGIN TRANSACTION`, or `COPY T FROM 'x.csv'` is parsed
- **THEN** parsing fails with a feature identifier for that statement type and the statement's span

#### Scenario: Unsupported expression
- **WHEN** a read query uses a parameter, a factorial, a bitwise operator, or a cast
- **THEN** parsing fails with a feature identifier for that expression kind and the expression's span

#### Scenario: Unsupported query structure
- **WHEN** a read query uses `UNION`, `UNWIND`, in-query `CALL`, or a `SHORTEST`, `ALL SHORTEST`, `WSHORTEST` or `ALL WSHORTEST` relationship, including inside a `WITH` query part, an `OPTIONAL MATCH` pattern or a subquery pattern
- **THEN** parsing fails with a feature identifier for that construct and its span

#### Scenario: Join hint on an optional match
- **WHEN** an `OPTIONAL MATCH` clause carries a join hint
- **THEN** parsing fails with the same join-hint feature identifier and span as for a hinted `MATCH`

#### Scenario: Failure before later work
- **WHEN** any statement in the input is unsupported
- **THEN** no statement is returned to the caller and no binder, catalog, or storage work starts

## ADDED Requirements

### Requirement: Arithmetic transformation
Binary `+`, `-`, `*`, `/`, `%` and `^` SHALL become function expressions named by the operator symbol, folded left-deep, with the native raw name `<left> <op> <right>`. A unary minus on an operand that is not a number literal SHALL wrap it in one `NEGATE` function per minus sign. Minus signs on a number literal SHALL keep folding into the literal.

#### Scenario: Left-deep addition
- **WHEN** `a.x + 1 - a.y` is parsed
- **THEN** the root is function `-` whose left child is function `+` over `a.x` and `1`, and whose right child is `a.y`

#### Scenario: Multiplication binds tighter
- **WHEN** `a.x + a.y * 2 % 3` is parsed
- **THEN** the root is `+`, and its right child is `%` over `*` of `a.y` and `2`, and `3`

#### Scenario: Power
- **WHEN** `a.x ^ 2` is parsed
- **THEN** it becomes function `^` over `a.x` and `2`

#### Scenario: Negated property
- **WHEN** `- - a.x` and `-5` are parsed
- **THEN** the first becomes `NEGATE(NEGATE(a.x))` and the second the INT64 literal `-5`

#### Scenario: Raw names
- **WHEN** an unaliased projection `a.x + 1` and `-a.x` are parsed
- **THEN** their raw names equal those the native `v0.22.1` transformer derives

### Requirement: CASE transformation
`CASE` SHALL become a parsed case expression holding the optional case operand, the WHEN/THEN alternatives in source order and the optional ELSE, with the raw name native derives from the expression's text.

#### Scenario: Searched case
- **WHEN** `CASE WHEN a.x > 1 THEN 'big' ELSE 'small' END` is parsed
- **THEN** it becomes a case expression with no case operand, one alternative and an ELSE

#### Scenario: Simple case
- **WHEN** `CASE a.x WHEN 1 THEN 'one' WHEN 2 THEN 'two' END` is parsed
- **THEN** it becomes a case expression with operand `a.x`, two alternatives in source order and no ELSE

#### Scenario: Case raw name keeps whitespace
- **WHEN** an unaliased `CASE  WHEN a.x > 1 THEN 1 END` is parsed
- **THEN** its raw name equals the native raw name for that text

### Requirement: Retired arithmetic and CASE syntax codes
The unsupported-syntax entries `ARITHMETIC_OPERATOR` (code 80) and `CASE_EXPRESSION` (code 87) SHALL be removed and their codes retired, not reused. `UNARY_OPERATOR` (code 81) SHALL remain for factorial only. The parser corpus SHALL pin the accepted arithmetic and CASE shapes in place of their rejections.

#### Scenario: Retired codes
- **WHEN** the unsupported-syntax entries are listed
- **THEN** no entry is named `ARITHMETIC_OPERATOR` or `CASE_EXPRESSION`, and no entry uses code 80 or 87

#### Scenario: Factorial stays unsupported
- **WHEN** `RETURN 5!` is parsed
- **THEN** parsing fails with identifier `UNARY_OPERATOR` and the span of the factorial expression

#### Scenario: Corpus pins accepted shapes
- **WHEN** the parser corpus runs
- **THEN** its arithmetic, unary minus, power, searched CASE and simple CASE entries parse, and no entry expects an arithmetic or CASE rejection; the tree shapes and raw names of these forms are pinned by the transformation scenarios above
