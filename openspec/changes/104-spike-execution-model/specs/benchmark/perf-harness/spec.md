# Spec Delta

## ADDED Requirements

### Requirement: Remote measurement session
Performance numbers that a gate or decision record relies on SHALL come from a scripted session on one dedicated instance. The session SHALL record the instance facts (instance type, CPU model and flags, core map, kernel, memory, steal time per phase), pin every measured process to CPUs whose SMT siblings stay idle, run its phases one at a time, each under a finite timeout, and run a noise calibration at its start, middle and end. The session scripts SHALL be committed; raw result files SHALL NOT be committed.

#### Scenario: Instance facts recorded
- **WHEN** a session completes
- **THEN** its results hold the instance type, the CPU model and flags, the core map, the CPU placement used for each phase, and the steal time before and after each phase

#### Scenario: Restart after a dropped connection
- **WHEN** the session script is started again after an interruption
- **THEN** it skips every phase that finished and continues with the first unfinished one

#### Scenario: Unstable instance
- **WHEN** the first calibration fails the noise rule
- **THEN** the session stops before any measured phase and records why

### Requirement: Noise rule for recorded numbers
A recorded performance number SHALL carry its run-to-run spread, and SHALL be labelled a fact only when its session is stable (every calibration median within 3 % of the first and each calibration's spread at most 5 %) and its own spread is at most 5 %. Any other number SHALL be labelled noisy, and no decision SHALL rest on a noisy number.

#### Scenario: Noisy number
- **WHEN** a query's `(p95 - median) / median` is 8 % in a stable session
- **THEN** the report lists the number with its spread and the label noisy, and no kill criterion is evaluated on it

#### Scenario: Drifting session
- **WHEN** the last calibration's median is 6 % above the first's
- **THEN** every number of the session is labelled noisy
