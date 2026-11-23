## ADDED Requirements

### Requirement: Typed data without native divergences
The typed experiment generator SHALL NOT write a negative zero, and its group-by queries SHALL aggregate a `FLOAT` or `DOUBLE` column only with `min`, `max` or `count`, so every typed query has one correct result at every worker count. The committed typed query files SHALL equal the generator's output. A self-test of the generator SHALL check all three in `check`.

#### Scenario: No negative zero
- **WHEN** the self-test generates scale `tiny`
- **THEN** no `FLOAT` or `DOUBLE` field of either table and no element of the `DOUBLE` array is a negative zero

#### Scenario: Group over a floating column
- **WHEN** the self-test lists the group-by queries of every scale
- **THEN** each one that aggregates a `FLOAT` or `DOUBLE` column uses only `min`, `max` and `count` for it

#### Scenario: Stale query file
- **WHEN** a committed typed query file differs from the generator's output
- **THEN** the self-test fails and names the file

### Requirement: Per-fork medians in the result
The runner result SHALL state, per query and mode, the warm median of every fork beside the pooled statistics, in fork order, so a query whose forks disagree is visible.

#### Scenario: Bimodal query
- **WHEN** a query runs in two forks whose measured times are 1-10 ns and 101-110 ns
- **THEN** the result lists the fork medians 5.5 ns and 105.5 ns, and the pooled statistics over all 20 runs are unchanged
