## MODIFIED Requirements

### Requirement: Warm-up of a published stage
In adaptive mode a newly compiled region class SHALL start cold, and no morsel SHALL run on it until it is warm; an operator stage's class warms as the requirement "Warm-up of a published operator stage" states, by the same warm rule. While a published class is cold, a worker running the region interpreted SHALL, at a morsel boundary, evaluate the boundary batch a bounded number of times on a dry generated state whose results are discarded, as long as the key's foreground warm-up time stays within a fixed share of the interpreted time its regions spent: a boundary SHALL run further quanta while the class is cold, no quantum failed and the key's warm-up time stays within its share, so interpreted time of earlier executions buys warm-up at once. One quantum per boundary (the runs rule) SHALL stay selectable as a measurement control. The class SHALL become warm once enough evaluations ran, C2's compile thresholds were passed (counting evaluations and, for batches of few rows, their rows), enough wall time passed after them for the compile to finish, and either the time per input row of the last evaluations is within a fixed factor of the best seen for batches of similar size or a bounded number of further quanta ran; an evaluation that failed SHALL NOT count as a warm-up sample, though its time counts against the share; a class already warm when a statement is prepared (a stage-cache hit) SHALL stay warm. The profile SHALL report each region's warm-up evaluations and time.

#### Scenario: A cold class runs no morsel
- **WHEN** a region's class is published cold and the region's input has several morsels
- **THEN** every morsel runs interpreted, the profile reports warm-up evaluations above zero, and the result equals the interpreted result

#### Scenario: Warm-up is bounded by the interpreted time
- **WHEN** a short execution of a region whose class is cold ends
- **THEN** the region's warm-up time is at most its share of the key's interpreted time plus one quantum

#### Scenario: Warm-up failures stay silent
- **WHEN** a dry warm-up evaluation of a batch raises an evaluation error
- **THEN** the warm-up quantum ends, and the batch's error, if any, is raised by the interpreted path in its own order

#### Scenario: Shrinking batches
- **WHEN** a class is warmed on one full batch and then only on batches of 16 rows
- **THEN** it becomes warm as soon as full batches alone would make it warm, within one quantum

#### Scenario: A failed batch does not poison the key
- **WHEN** a warm-up quantum fails on its first row and later quanta of the same key run without error
- **THEN** the class becomes warm after the same quanta as without the failed one

#### Scenario: Unsettled time is bounded
- **WHEN** the time per row of every quantum keeps rising
- **THEN** the class becomes warm at most 16 quanta after the other conditions hold

#### Scenario: One-row batches wait for C2
- **WHEN** a class is warmed only on batches of one row
- **THEN** it is not warm before 5,000 evaluations ran and the compile margin passed after them

#### Scenario: The share rule
- **WHEN** a cold class's key already spent one second interpreted and a region runs four one-batch morsels
- **THEN** under the runs rule at most one quantum of 64 evaluations runs per boundary, and by default (the share rule) more evaluations run

