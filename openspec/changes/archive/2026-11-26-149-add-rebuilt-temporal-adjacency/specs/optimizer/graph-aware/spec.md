# Spec Delta

## ADDED Requirements

### Requirement: Windowed extend access path
With temporal adjacency `AUTO` or `EAGER`, an extend that owns a range conjunct on a supported relationship property SHALL plan the temporal adjacency when the conjunct's estimated pass fraction is at most the recorded threshold, or when a bound is a parameter. The choice SHALL change no row, and `EXPLAIN` SHALL show it on the extend as `adjacency=REBUILT(<property>)`.

#### Scenario: Narrow window
- **WHEN** an extend owns `t.ts >= timestamp('2024-10-01') AND t.ts < timestamp('2024-10-03')` on a timestamp property and temporal adjacency is `AUTO`
- **THEN** its `EXPLAIN` line shows `adjacency=REBUILT(ts)` and the query returns the rows of the plain extend

#### Scenario: Whole-range window
- **WHEN** the estimated pass fraction of the owned range is above the threshold, such as a window over the whole year of the data
- **THEN** the extend reads every edge and its `EXPLAIN` line shows no adjacency

#### Scenario: Predicate not owned
- **WHEN** the range conjunct stays in a filter above the extend, because it reads a sibling list or may raise before it
- **THEN** no temporal adjacency is planned for that extend
