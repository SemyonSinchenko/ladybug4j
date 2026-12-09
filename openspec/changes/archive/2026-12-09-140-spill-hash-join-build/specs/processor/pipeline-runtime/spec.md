## ADDED Requirements

### Requirement: Task re-executes a pipeline per join pass
A task whose join probe drives passes SHALL run its workers once per pass, with fresh source shared state, fresh local states, result sets and worker scopes, and the same sink and non-source shared states. Worker `w` of pass `k` SHALL publish to its sink as worker `k x maxThreads + w`, and every sink's shared state SHALL size its worker slots for all passes. Shared states SHALL be finalized once, after the last pass.

#### Scenario: Sink sees every pass
- **WHEN** a pipeline runs three passes with two workers
- **THEN** its sink's shared state receives six worker publications and is finalized once
