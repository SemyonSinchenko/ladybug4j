# Spec Delta

## ADDED Requirements

### Requirement: Readable padding past the last bitmap word
Validity bitmaps, Boolean value bitmaps, and selection bitmaps that the engine allocates SHALL have at least 8 readable bytes past the byte that holds their last bit. The padding SHALL be zero, SHALL be counted by the memory governor, and SHALL NOT change exported buffer lengths or the rule that unused validity tail bits are zero.

#### Scenario: Word load at the last word
- **WHEN** a 64-bit word is loaded at the last bit position of an engine-allocated validity bitmap
- **THEN** the load reads within the allocation, and the bits past the last row are zero

#### Scenario: Export unchanged
- **WHEN** a padded validity buffer is exported through the Arrow C Data Interface
- **THEN** the exported buffer length equals the unpadded length and no padding byte is visible
