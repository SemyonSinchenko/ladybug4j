# Spec Delta

## ADDED Requirements

### Requirement: Admission reserves the allocator's rounded capacity
Before allocating a buffer, admission SHALL reserve exactly the capacity that the serving allocator's rounding policy returns for the request: the next power of two below the allocator's chunk size, and the requested size at or above it. The allocation SHALL fail deterministically when the buffer's capacity differs from the reservation, and that failure SHALL NOT occur for any request size the allocator serves.

#### Scenario: Request above the chunk size
- **WHEN** an owner allocates 24,250,000 bytes from an allocator whose chunk size is 16 MiB
- **THEN** admission reserves 24,250,000 bytes, the allocation succeeds, and the governor's current bytes equal the buffer's capacity

#### Scenario: Request below the chunk size
- **WHEN** an owner allocates 3 bytes
- **THEN** admission reserves 4 bytes and the buffer's capacity is 4

#### Scenario: Sizes around the boundary
- **WHEN** owners allocate 2^24−1, 2^24 and 2^24+1 bytes and then close
- **THEN** each reservation equals its buffer's capacity (2^24, 2^24 and 2^24+1), and the governor's current bytes return to zero
