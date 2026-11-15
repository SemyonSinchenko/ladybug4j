# Spec Delta

## ADDED Requirements

### Requirement: Neighbour properties read by offset
A property of a node reached by extend SHALL be read from its column at the node's offset, without a primary-key lookup, wherever native `v0.22.1` reads it that way.

#### Scenario: Tag names of a person's interests
- **WHEN** a query extends from persons over `hasInterest` and returns `t.name`
- **THEN** the plan reads `t.name` by the tag's offset and contains no primary-key lookup for it
