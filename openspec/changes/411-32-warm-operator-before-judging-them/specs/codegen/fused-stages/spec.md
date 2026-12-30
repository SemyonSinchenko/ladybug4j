## ADDED Requirements

### Requirement: Warm-up of a published operator stage
In adaptive mode an operator's compiled stage SHALL start cold. While it is cold, a worker SHALL run a morsel on it only under the binding's single claim, which one worker of the binding holds at a time and releases at its next morsel boundary and when its operator closes on success, error or cancellation, and only while the extra time of the binding's cold morsels so far (their generated time minus the same batches at the interpreted average, never below zero) is within a quarter of the interpreted time the binding measured; other morsels run interpreted. Every batch of a cold morsel SHALL be timed. Its time SHALL feed the warm rule of the stage's keys and the extra time, and SHALL NOT enter the averages the path choice compares. Warm state SHALL be kept per stage key, so statements that share a class share its warm-up; an operator stage is warm when every part's key is warm, a class compiled anew starts cold, and a class already warm at prepare stays warm. A forced generated path skips the warm-up. The profile SHALL report each operator stage's cold batches and their extra time.

#### Scenario: A slow start is forgiven
- **WHEN** an operator stage is three times slower than interpreted until it is warm and faster after
- **THEN** it becomes the preferred path within a bounded number of morsels after it is warm, and the result equals the interpreted result

#### Scenario: Warm-up is bounded
- **WHEN** an operator stage stays three times slower than interpreted
- **THEN** the extra time of its cold morsels is at most a quarter of the binding's interpreted time plus one morsel, and every other morsel runs interpreted

#### Scenario: Results do not depend on warm-up
- **WHEN** an aggregate runs with cold and warm morsels mixed over 1 and 4 workers
- **THEN** its result equals the interpreted result

#### Scenario: Cleanup
- **WHEN** an execution fails during a cold morsel
- **THEN** the claim is released, a later execution of the binding claims again and continues the warm-up, and no buffer leaks

## MODIFIED Requirements

### Requirement: Warm-up of a published stage
In adaptive mode a newly compiled region class SHALL start cold, and no morsel SHALL run on it until it is warm; an operator stage's class warms as the requirement "Warm-up of a published operator stage" states, by the same warm rule. While a published class is cold, a worker running the region interpreted SHALL, at a morsel boundary, evaluate the boundary batch a bounded number of times on a dry generated state whose results are discarded, as long as the key's foreground warm-up time stays within a fixed share of the interpreted time its regions spent. The class SHALL become warm once enough evaluations ran, C2's compile thresholds were passed (counting evaluations and, for batches of few rows, their rows), enough wall time passed after them for the compile to finish, and either the time per input row of the last evaluations is within a fixed factor of the best seen for batches of similar size or a bounded number of further quanta ran; an evaluation that failed SHALL NOT count as a warm-up sample, though its time counts against the share; a class already warm when a statement is prepared (a stage-cache hit) SHALL stay warm. The profile SHALL report each region's warm-up evaluations and time.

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


### Requirement: Morsel-boundary switch
When a region's warm compiled stage is published, or an operator's compiled stage is published and warm, during an adaptive execution, each worker SHALL choose the path of its next morsel at the morsel boundary, into the same worker state, in either direction: the path with the lower decaying average time (per input row for a region, per batch for an operator stage), measured on both paths by every worker of the prepared statement, becomes the preferred path only by a relative margin of 3 % over the preferred path, which every worker of the prepared statement shares and which an exploring morsel does not change; every 32nd morsel of the region or of the operator's binding, counted over every worker and execution, runs on the other path so both averages stay current. The profile SHALL count exploring morsels apart from changes of the preferred path. Every batch of a morsel SHALL run on one path; a single-morsel pipeline stays on the path it started on; results SHALL equal a run without a switch. A test option SHALL force the generated path wherever one is published.

#### Scenario: Switch in multi-worker execution
- **WHEN** a long adaptive query with an eligible filter and projection region, or an aggregate sink, runs with 4 workers with the generated path forced, and the compiled stage is published while the scan has morsels left
- **THEN** the result multiset equals the interpreted result, at least one worker evaluates batches on both paths, and no morsel has batches on both paths

#### Scenario: Published binding observed once per morsel
- **WHEN** a compiled stage is published while a worker is inside a morsel
- **THEN** the worker finishes that morsel interpreted and chooses the path of its next morsel at that morsel's first batch

#### Scenario: Single-morsel pipeline
- **WHEN** a region's pipeline has one morsel and its compilation finishes during the execution
- **THEN** the execution stays interpreted for that region, and the statement's next execution chooses its path at start

#### Scenario: Fused aggregate arguments across a switch
- **WHEN** a grouped aggregate with fused arguments runs in adaptive mode with a zero time budget until its region runs generated
- **THEN** every execution, before and after the switch, returns the interpreted rows

#### Scenario: Cleanup after a switch
- **WHEN** an execution whose region switched ends by success, error or cancellation
- **THEN** the interpreted and generated worker states each release every buffer they own exactly once, and no leak is reported

#### Scenario: Short executions explore
- **WHEN** a statement whose pipeline has fewer than 32 morsels is executed repeatedly after its stage was published and warmed
- **THEN** some later execution runs a morsel on the path the averages do not prefer

#### Scenario: A slower generated path switches back
- **WHEN** a worker runs a morsel generated and the region's averages then show the generated path slower per input row than the interpreted one beyond the margin
- **THEN** the worker runs its next morsel interpreted, the sink of a fused region updates itself again, the profile counts one switch back, and the result equals the interpreted result

#### Scenario: Exploration returns
- **WHEN** the averages of the two paths differ by less than the margin and a worker runs an exploring morsel
- **THEN** its next non-exploring morsel runs the preferred path, and over 320 morsels with 1 or 8 workers exactly every 32nd runs the other path

#### Scenario: One preference for all workers
- **WHEN** one worker's flush makes the other path faster beyond the margin
- **THEN** every worker runs its next non-exploring morsel on the new preferred path, and the profile counts one change of the preferred path

#### Scenario: An operator stage is judged warm
- **WHEN** an operator stage is published cold and becomes warm during an execution
- **THEN** the path choice holds no generated sample from the cold morsels, and its first generated sample comes from the first warm morsel
