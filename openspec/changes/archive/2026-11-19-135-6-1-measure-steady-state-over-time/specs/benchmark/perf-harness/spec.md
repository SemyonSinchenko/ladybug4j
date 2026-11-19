# Spec Delta

## MODIFIED Requirements

### Requirement: Measured executions and statistics
After warm-up, a fork SHALL run measured executions until it has both the configured number of runs and the configured minimum measurement time, stopping early only when the maximum measurement time is reached after at least one execution. Each measured time SHALL span from the start of execution until the result is fully drained and released. The result SHALL report run count, median, p95, mean and minimum over the measured runs of all forks.

#### Scenario: Statistics over measured runs
- **WHEN** a query is measured with 10 runs in each of 2 forks
- **THEN** its result reports 20 runs, and its median, p95, mean and minimum are computed over exactly those 20 times

#### Scenario: Minimum measurement time
- **WHEN** a query whose execution takes about 3 ms is measured with 30 runs and a minimum measurement time of 5 s
- **THEN** the fork measures until 5 s have passed, and reports all executions of that time

#### Scenario: Prepare is not measured warm
- **WHEN** measured executions run
- **THEN** no measured execution parses, binds, plans or lowers the query again

## ADDED Requirements

### Requirement: Slow-streak facts per fork
The runner SHALL record per fork the share of measured executions slower than 1.5 times that fork's median and the longest run of consecutive such executions.

#### Scenario: Intermittent slow executions
- **WHEN** a fork's measured executions alternate between a fast time and a time three times as long, in streaks
- **THEN** the fork's slow share is above zero and its longest slow streak is the longest such streak
