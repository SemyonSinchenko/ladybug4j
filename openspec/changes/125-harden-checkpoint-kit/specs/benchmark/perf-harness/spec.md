# Spec Delta

## ADDED Requirements

### Requirement: Cut steps leave no process behind
A session step that the kit cuts at its bound, times out or stops SHALL end its whole process tree before the next step starts, and the kit SHALL record a step whose processes did not end as failed.

#### Scenario: Runner cut mid-cell
- **WHEN** a phase bound cuts a runner cell while a fork JVM runs
- **THEN** the fork JVM ends before the next step starts, and the next calibration runs on an idle machine

### Requirement: Comparable windows in a comparison
The two sides of every ratio a checkpoint report computes SHALL use the same warm-up and measuring windows, and the report SHALL flag any pair that does not.

#### Scenario: Adaptive against interpreted
- **WHEN** the report compares an adaptive-mode cell with its interpreted baseline
- **THEN** both cells used the same windows, or the ratio is flagged
