# Spec Delta

## ADDED Requirements

### Requirement: Page cache holds the PAGE_CACHE pool
Each database's page cache SHALL be the only production holder of `PAGE_CACHE`. It SHALL register as that pool's evictor when the database opens. A page-cache reservation denied at the pool share or the free budget SHALL make the cache reuse its own unpinned frames and MUST NOT wait.

#### Scenario: Cache grows only within its share
- **WHEN** scans read more distinct pages than the `PAGE_CACHE` share holds while the rest of the budget is free
- **THEN** `PAGE_CACHE` current bytes never exceed the share, the cache reuses unpinned frames, and no other pool's usage changes

#### Scenario: Cache denial never waits
- **WHEN** execution holds the free budget and the page cache needs a new frame
- **THEN** the cache reuses an unpinned frame of its own without waiting, and execution's reserved bytes are unchanged

### Requirement: Page cache eviction is non-blocking
When the budget asks the page cache to evict, the cache SHALL release only unpinned frame memory, SHALL report exactly the bytes it released, and MUST return without waiting for pins, loads, or other evictions; when it cannot evict without waiting it SHALL report zero bytes.

#### Scenario: Eviction reports released bytes
- **WHEN** an execution reservation makes the page cache evict
- **THEN** the bytes the cache reports equal the decrease of `PAGE_CACHE` current bytes, and the pool's evicted-bytes counter grows by that amount

#### Scenario: Busy cache does not block the requester
- **WHEN** an execution reservation asks for eviction while another thread is growing or evicting the cache
- **THEN** the eviction call returns without waiting, and the reservation proceeds to its retry and bounded wait

### Requirement: Page cache released before budget close
`Database.close()` SHALL release every page-cache frame before it closes the budget, so a clean close reports zero `PAGE_CACHE` bytes. Frames still pinned at close SHALL be reported as a leak under the page-cache holder.

#### Scenario: Clean close empties the cache pool
- **WHEN** a database that ran several queries closes after every result was closed
- **THEN** close succeeds and `PAGE_CACHE` reports zero current bytes

#### Scenario: Pinned frame at close is a named leak
- **WHEN** a page pin is still outstanding when the database closes
- **THEN** the leak diagnostic names the page-cache holder, `PAGE_CACHE`, and the bytes of the frames that could not be released
