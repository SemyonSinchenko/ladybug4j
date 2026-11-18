# Spec Delta

## ADDED Requirements

### Requirement: Group keys compared as words
When the group keys are Booleans, integers, 128-bit integers or internal IDs that fit two 64-bit words, a worker's directory SHALL keep each entry's key words, and a batch whose key vectors hold no null SHALL find entries by comparing words, not stored entries. An entry with a null key SHALL never match such a batch. Other keys SHALL keep the stored compare. Results SHALL equal the stored compare's.

#### Scenario: Null key entry ahead of an equal value
- **WHEN** all keys share one hash, an entry for a null key whose vector row held the value 5 is inserted after a directory reset, and a later batch without nulls carries the key 5
- **THEN** the key 5 gets its own entry, and the null key keeps one entry of its own

#### Scenario: Batches with and without nulls
- **WHEN** batches with null keys and batches without them alternate over `INT8`, `BOOL`, `UINT64`, `INT128`, internal-ID and two-column keys, through directory growth and under a constant hash
- **THEN** rows share an entry exactly when their keys are equal, and the entry count equals the number of distinct keys
