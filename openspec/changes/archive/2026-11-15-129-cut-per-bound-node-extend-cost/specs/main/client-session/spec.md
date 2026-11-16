# Spec Delta

## ADDED Requirements

### Requirement: Profiled run
A prepared handle SHALL run with or without its profile requested. A profiled run SHALL record every operator's time for the handle's profile; an unprofiled run SHALL report zero operator times and every other metric as before. The Python `execute(query, profile=True)` and the TUI SHALL run profiled.

#### Scenario: Python profile has operator times
- **WHEN** a query is executed with `profile=True` and read to its end
- **THEN** its profile's `time_nanos` row is positive for every operator that produced a batch
