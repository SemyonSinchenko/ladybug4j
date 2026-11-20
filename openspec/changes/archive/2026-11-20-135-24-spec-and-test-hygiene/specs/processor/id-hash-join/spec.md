## MODIFIED Requirements

### Requirement: Steady-state mark and count probe allocation
The mark and count probes SHALL allocate no Java object per probe tuple or per batch in steady state, under the steady-state allocation measurement, on the matched and unmatched paths, and for flat and unflat mark probes.

#### Scenario: Mark and count probe allocation budget
- **WHEN** a mark join and a count join each probe many steady-state batches that mix matches and misses
- **THEN** the per-thread allocated bytes stay within the probe allocation budget the inner join meets
