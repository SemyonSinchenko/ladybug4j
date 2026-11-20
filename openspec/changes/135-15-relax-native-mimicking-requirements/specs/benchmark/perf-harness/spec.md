## MODIFIED Requirements

### Requirement: Noise rule for recorded numbers
A recorded performance number SHALL carry its run-to-run spread and its session's stability verdict. A session SHALL be stable when every calibration median is within 3 % of the first and each calibration's spread is at most 5 %; this is the noise rule that session calibration applies. Each gate SHALL state its own acceptance rule in its change's design, such as the per-fork medians it compares and the threshold a ratio must meet. A number that falls outside its gate's acceptance rule, or that a session which is not stable recorded, SHALL be labelled noisy. A number that no gate covers SHALL be labelled noisy when its own spread exceeds 5 %. No decision SHALL rest on a noisy number.

#### Scenario: Noisy number
- **WHEN** a query's `(p95 - median) / median` is 8 % in a stable session and no gate covers the number
- **THEN** the report lists the number with its spread and the label noisy, and no decision rests on it

#### Scenario: Drifting session
- **WHEN** the last calibration's median is 6 % above the first's
- **THEN** every number of the session is labelled noisy

#### Scenario: Gate states its own rule
- **WHEN** a gate's design accepts a ratio from per-fork medians when every fork stays within the gate's stated threshold, and one fork exceeds it
- **THEN** the report lists the gate's numbers with their spread and the session's stability verdict, and labels that ratio noisy
