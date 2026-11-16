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

### Requirement: Profiles build only the datasets they read
A session profile's dataset phase SHALL build exactly the datasets its phases read, and the kit's offline check SHALL fail for a profile phase that does not name the datasets it reads.

#### Scenario: Profile without temporal cells
- **WHEN** a profile none of whose phases reads temporal `medium` or `large` runs its dataset phase
- **THEN** neither dataset is built

### Requirement: Cells start only when they can end within their phase
Before a runner cell starts, the kit SHALL compute the cell's longest possible time from its query count, modes, forks and windows, and SHALL skip the cell, recording why, when that time exceeds what is left of the phase; the phase SHALL continue with its next cell.

#### Scenario: Long cell late in a phase
- **WHEN** a typed cell whose longest time is 50 minutes would start with 10 minutes left in its phase
- **THEN** the cell does not start, its skip is recorded with both times, and the phase's next cell is considered
