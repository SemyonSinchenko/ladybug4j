# Spec Delta

## ADDED Requirements

### Requirement: Decision families compared within one session
A checkpoint SHALL run the base tree and HEAD interleaved in the same session for every family its decision rests on, and its report SHALL label ratios against another session as context.

#### Scenario: Host drift between sessions
- **WHEN** native's times differ by more than the noise rule between this session and the previous one
- **THEN** the decision tables still come from this session's interleaved base and HEAD cells
