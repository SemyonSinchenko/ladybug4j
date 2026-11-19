# Spec Delta

## ADDED Requirements

### Requirement: Checkpoint timing cells use the steady-state windows
Every timing cell of a checkpoint or re-baseline session, native and Ladybug4j alike, SHALL run with at least 20 s of minimum warm-up, the compile-quiescent warm-up rule, at least 30 measured runs and at least 5 s of measurement. The checkpoint report SHALL flag every ratio that uses a cell measured with shorter windows, and SHALL label a cross-session comparison with a session whose windows differ as context.

#### Scenario: Typed cell
- **WHEN** a re-baseline session runs a typed `medium` cell
- **THEN** both the native and the Ladybug4j cell warm up for at least 20 s until compile-quiescent and measure at least 30 runs and 5 s

#### Scenario: Earlier session with short windows
- **WHEN** the report compares a ratio with a previous session whose typed cells warmed up for 2-5 s
- **THEN** the previous value is shown labelled context, and the comparison is not counted as a change
