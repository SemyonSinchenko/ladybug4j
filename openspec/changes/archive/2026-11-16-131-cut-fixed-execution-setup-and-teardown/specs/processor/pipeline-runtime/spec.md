# Spec Delta

## ADDED Requirements

### Requirement: Region members zeroed on hand-out
An execution region SHALL zero each member slice when it hands the slice out, and SHALL NOT zero-fill a region chunk when it draws one. Every member SHALL still read as a zeroed buffer, also when the allocator hands the region memory that an earlier region wrote.

#### Scenario: Reused memory
- **WHEN** a region's members are written, the region closes, and a later region allocates members from the same allocator
- **THEN** every byte of every new member reads as zero
