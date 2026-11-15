# Spec Delta

## ADDED Requirements

### Requirement: Bounded per-bound-node cost of extend
The work a one-direction extend and the operators above it do per bound node SHALL stay within the documented multiple of native `v0.22.1`'s per-bound-node time on the fan-out ladder, at one worker, for every query kind of the ladder.

#### Scenario: Degree-1 bucket
- **WHEN** the fan-out ladder's degree-1 count query runs at one worker
- **THEN** its time per bound node is within the documented multiple of native's
