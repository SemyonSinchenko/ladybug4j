# Spec Delta

## MODIFIED Requirements

### Requirement: Warm-up until stable
After the cold execution, a fork SHALL warm up by repeating the prepared execution for at least the minimum warm-up time, then until the last window of runs has a relative spread `(max − min) / median` at most the configured bound and the JIT compiled for at most 10 ms during the last second or more of warm-up, or the maximum warm-up time is reached. The native runner, which has no JIT, and a JVM that does not expose its compilation time SHALL warm up on the spread alone. The result SHALL record the warm-up runs, time, whether it ended stable, and, when it did not, whether the spread, the compilation or both failed.

#### Scenario: Stable warm-up
- **WHEN** a query's last window of warm-up runs has a relative spread within the bound after the minimum time and the JIT compiled for at most 10 ms during the last second
- **THEN** warm-up ends, and the result records the warm-up as stable with its run count and time

#### Scenario: Compilation still running
- **WHEN** a query's last window is within the spread bound but the JIT compiled for more than 10 ms since the quiet span began less than a second ago
- **THEN** warm-up continues

#### Scenario: Warm-up never stabilizes
- **WHEN** a query's spread stays above the bound, or compilation keeps running, until the maximum warm-up time
- **THEN** warm-up ends at the maximum, measurement still runs, and the result records the warm-up as not stable with the condition that failed

## ADDED Requirements

### Requirement: JIT compilation facts per fork
The Java runner SHALL record per fork the JIT compilation time accrued during warm-up and during the measured window, and the number of C2 compilations in the measured window when the JVM exposes it; a fact the JVM does not expose SHALL be recorded as absent, never as zero.

#### Scenario: Compilation in the measured window
- **WHEN** a method is compiled while measured executions run
- **THEN** that fork's measured-window compilation time is above zero
