# Spec Delta

## ADDED Requirements

### Requirement: Grouped buffers under one owner
Buffers that are allocated together, belong to one scope, and are released together SHALL be able to share one memory owner over one allocation, as members of a group. Each member SHALL be a range of the allocation that starts at a 64-byte offset, and its segment SHALL be bounded to that range. The group SHALL follow the one-owner, retainable-lease model and the owner-level segment lifetime unchanged.

#### Scenario: Saved member segment after group release
- **WHEN** a caller saves the segment of one member, and the group's owner and every lease on it close, in either lifetime mode
- **THEN** access through the saved segment fails deterministically

#### Scenario: Member access is bounded
- **WHEN** a caller reads or writes one byte past the end of a member's segment
- **THEN** the access fails deterministically, and the neighboring member's bytes are unchanged

#### Scenario: Members read as fresh buffers
- **WHEN** a group of vector buffers is allocated, one for each supported vector layout
- **THEN** every member reads as a freshly allocated buffer of the same layout would: zeroed values, the layout's initial validity, and zeroed publication tails

#### Scenario: Owner counters reconcile with groups
- **WHEN** the instrumented lifecycle test allocates, reuses, transfers, and closes grouped and ungrouped buffers
- **THEN** owner allocations and releases, retains and releases, and arena creations and closes reconcile, and current owned native bytes return to baseline

### Requirement: Group membership, growth, and publication
A buffer that grows SHALL NOT be a member of a group, and a member that must grow SHALL move to an owner of its own. Exporting a member SHALL expose only the member's range and SHALL keep the whole group alive and accounted until the export is released. A group SHALL move to a result scope as a whole.

#### Scenario: Published member keeps the group alive
- **WHEN** one member is exported as an Arrow buffer and the group's owner and every lease then close
- **THEN** the exported buffer reads exactly the member's range until the export is released, the group's bytes stay accounted until then, and afterwards they return to the governor

#### Scenario: Growth leaves the group
- **WHEN** a vector's variable-length data must grow beyond its initial allocation
- **THEN** the grown buffer has an owner of its own, the replaced buffer is released at once, and the vector's other buffers stay in their group

#### Scenario: Result transfer moves the whole group
- **WHEN** a scope that holds a group is transferred to a result scope
- **THEN** every member stays readable until the result closes, and the group is released once afterwards
