# Spec Delta

## ADDED Requirements

### Requirement: Hot loops without per-access memory checks
The inner loops of storage decode, validity reads, and string and comparison kernels SHALL validate their segments once per batch or page and SHALL compile without a per-element liveness, bounds, alignment or read-only check inside the loop, shown by a recorded compiled-code analysis of each loop.

#### Scenario: Profiled hot loop
- **WHEN** an LDBC query whose profile is dominated by one of these loops runs in steady state
- **THEN** memory-check leaf frames (session, bounds, alignment and read-only checks, offset computation, byte reads), not counting bulk copies, are at most 10 % of its execution samples
