## MODIFIED Requirements

### Requirement: Measured time without per-row cost
The measured time SHALL be sampled: one region call or operator batch in a fixed number per path (16, and the first two of each path in a worker's execution) is timed with one clock read pair around the running path and one per input pull, with its input rows (a region over flat values only counts one row per batch); untimed calls read no clock and count no rows. Samples accumulate in worker-local primitives per path and are added to the shared averages at most once per morsel or per flush interval (default 1,024 batches). The first timed call of each path in a worker's execution is a warm-in: its time counts for the compile trigger and the profile but SHALL NOT reach the path choice's averages. The interpreted time, with every untimed call priced at the worker's average timed call, SHALL also feed the compile trigger. The profile SHALL report each adaptive region's interpreted and generated measured time and its switches back.

#### Scenario: Measured time in the profile
- **WHEN** an adaptive region runs interpreted batches under a test clock
- **THEN** the profile reports the same measured time for every execution of the statement, and the region line shows it as `interpretedTime`

#### Scenario: Steady-state allocation
- **WHEN** a warmed adaptive region evaluates further interpreted batches
- **THEN** the batches allocate no heap beyond the allocation tolerance

#### Scenario: Warm-in call not judged
- **WHEN** an adaptive operator stage measures 90 ticks per batch against 100 interpreted under a test clock, and the first call of every stage instance costs 1,000 ticks, with 1 and 4 workers
- **THEN** the generated path stays preferred with no switch back, and the averages are exactly 90 and 100 per batch

### Requirement: Morsel-boundary switch
When a region's warm compiled stage is published, or an operator's compiled stage is published and warm, during an adaptive execution, each worker SHALL choose the path of its next morsel at the morsel boundary, into the same worker state, in either direction: the path with the lower decaying average time (per input row for a region, per batch for an operator stage), measured on both paths by every worker of the prepared statement and decayed on both paths at every morsel a worker ends, whichever path it ran and whether or not its last flush carried samples (never per flush inside a morsel), becomes the preferred path only by a relative margin of 3 % over the preferred path, which every worker of the prepared statement shares and which an exploring morsel does not change; every 32nd morsel of the region or of the operator's binding, counted over every worker and execution, runs on the other path so both averages stay current. The profile SHALL count exploring morsels apart from changes of the preferred path. Every batch of a morsel SHALL run on one path; a single-morsel pipeline stays on the path it started on; results SHALL equal a run without a switch. A test option SHALL force the generated path wherever one is published.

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

#### Scenario: Cold interpreted samples fade
- **WHEN** a choice holds a first morsel of interpreted samples at 735 per unit, then generated morsels at 330 per unit whose last flush carries no sample, and every 32nd morsel explores the interpreted path at 250 per unit
- **THEN** the first such explore makes the interpreted path preferred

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

#### Scenario: A morsel of many flushes does not outweigh earlier morsels
- **WHEN** the averages hold ten morsels of a hundred flushes each, interpreted at 90 and generated at 100 per unit, and one more generated morsel adds a hundred flushes at 50 per unit
- **THEN** the interpreted path stays preferred through every flush of that morsel
