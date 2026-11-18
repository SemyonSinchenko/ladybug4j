# Spec Delta

## MODIFIED Requirements

### Requirement: Warm-up until stable
After the cold execution, a fork SHALL warm up by repeating the prepared execution for at least the minimum warm-up time, then until the last window of runs both has a relative spread `(max − min) / median` at most the configured bound and accrued no JIT compilation time other than C1 compilations totalling under 1 % of the window, or the maximum warm-up time is reached. The result SHALL record the warm-up runs, time, whether it ended stable, and, when it did not, whether the spread, the compilation or both failed.

#### Scenario: Stable warm-up
- **WHEN** a query's last window of warm-up runs has a relative spread within the bound after the minimum time and no compilation ran during it
- **THEN** warm-up ends, and the result records the warm-up as stable with its run count and time

#### Scenario: Compilation still running
- **WHEN** a query's last window is within the spread bound but C2 compiled during it
- **THEN** warm-up continues with the next window

#### Scenario: Warm-up never stabilizes
- **WHEN** a query's spread stays above the bound, or compilation keeps running, until the maximum warm-up time
- **THEN** warm-up ends at the maximum, measurement still runs, and the result records the warm-up as not stable with the condition that failed

## ADDED Requirements

### Requirement: JIT compilation facts per fork
The Java runner SHALL record per fork the JIT compilation time accrued during warm-up and during the measured window, and the number of C2 compilations in the measured window when the JVM exposes it; a fact the JVM does not expose SHALL be recorded as absent, never as zero.

#### Scenario: Compilation in the measured window
- **WHEN** a method is compiled while measured executions run
- **THEN** that fork's measured-window compilation time is above zero

### Requirement: Spare CPU for one-worker session cells
A remote measurement session SHALL run a one-worker Ladybug4j cell on two CPUs while the engine uses one worker, so that compiler and collector threads do not share the measured worker's CPU; the result SHALL record both CPUs.

#### Scenario: One-worker cell placement
- **WHEN** a session runs a query with one engine worker
- **THEN** the fork's CPU list has two CPUs and its engine worker count is one
