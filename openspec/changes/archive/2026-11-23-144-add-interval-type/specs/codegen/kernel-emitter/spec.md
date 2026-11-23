# Spec Delta

## ADDED Requirements

### Requirement: One definition per interval operation
Each `INTERVAL` operation SHALL have one per-value definition over two `long` words per interval operand. A definition with an `INTERVAL` result SHALL be a low and high pair; the high body SHALL detect the failure of all three fields, because the low body has no error sink, and its failure companion SHALL return the error for the same operands. No definition SHALL throw or allocate.

#### Scenario: Definition shape
- **WHEN** the extracted interval definitions are read
- **THEN** each takes two `long` arguments per interval operand, its result pair has the same arguments, and its null rule is propagation

#### Scenario: Failure in a low-word field
- **WHEN** an `INTERVAL` addition overflows only `months`, which only the low body computes
- **THEN** the high body reports the failure, and the companion names the interval overflow

#### Scenario: Both outputs agree
- **WHEN** seeded operands run through the low and high bodies
- **THEN** whenever no failure is reported, the two words equal the row reference result

#### Scenario: Zero divisor is not thrown
- **WHEN** an interval division receives a zero divisor
- **THEN** neither body throws, and the failure companion returns `Runtime exception: Divide by zero.`
