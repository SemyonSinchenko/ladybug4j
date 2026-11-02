# Spec Delta

## ADDED Requirements

### Requirement: Scripted remote measurement session
Performance numbers that a gate or decision record relies on SHALL come from a session on one dedicated instance, driven by committed session scripts. The session SHALL run its phases one at a time in a fixed order, each phase and each step under a finite timeout, and SHALL write every output and log into one results directory before the next phase starts. Raw result files SHALL NOT be committed.

#### Scenario: Restart after a dropped connection
- **WHEN** the session script is started again after an interruption
- **THEN** it skips every phase that finished and continues with the first unfinished one

#### Scenario: Restart inside a phase
- **WHEN** the session script is started again while a phase had finished some of its steps
- **THEN** it skips the finished steps of that phase and runs only the remaining ones

#### Scenario: Phase overrun
- **WHEN** a phase reaches its bound
- **THEN** the running step is stopped, the phase is recorded as overrun, and the session continues with the next phase

### Requirement: Instance facts and CPU placement
A session SHALL record the instance facts (instance type, CPU model and flags, microcode, core map, kernel, memory) and the steal time before and after each phase. It SHALL derive the CPU placement from the core map: the operating system and the controller processes on core 0, every measured process pinned to CPUs whose SMT siblings stay idle.

#### Scenario: Instance facts recorded
- **WHEN** a session completes
- **THEN** its results hold the instance type, the CPU model and flags, the core map, the CPU placement used for each phase, and the steal time before and after each phase

#### Scenario: Measured processes stay on their CPUs
- **WHEN** a single-threaded benchmark runs in the session
- **THEN** its process runs on the one logical CPU the placement names, and the controller that launched it runs on core 0

### Requirement: Session noise calibration
A session SHALL run a fixed noise calibration at its start, middle, and end: one fixed JMH benchmark and one fixed native query, each with enough repeated runs to compute its median and its run-to-run spread. When the first calibration fails the noise rule, the session SHALL stop before any measured phase, record why, and not resume on its own.

#### Scenario: Unstable instance
- **WHEN** the first calibration fails the noise rule
- **THEN** the session stops before any measured phase and records why

#### Scenario: Stopped session is not resumed
- **WHEN** the session script is started again after it stopped on the noise rule
- **THEN** it reports the recorded reason and runs no phase

### Requirement: Noise rule for recorded numbers
A recorded performance number SHALL carry its run-to-run spread, and SHALL be labelled a fact only when its session is stable (every calibration median within 3 % of the first and each calibration's spread at most 5 %) and its own spread is at most 5 %. Any other number SHALL be labelled noisy, and no decision SHALL rest on a noisy number.

#### Scenario: Noisy number
- **WHEN** a query's `(p95 - median) / median` is 8 % in a stable session
- **THEN** the report lists the number with its spread and the label noisy, and no kill criterion is evaluated on it

#### Scenario: Drifting session
- **WHEN** the last calibration's median is 6 % above the first's
- **THEN** every number of the session is labelled noisy
