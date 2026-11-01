# Spec Delta

## MODIFIED Requirements

### Requirement: Pinned read-only index scope
The system SHALL read index metadata, pages, and tree bytes only from validated normal non-`DESER_DEBUG`, little-endian LP64 Ladybug v0.22.1 storage-version-49 database files with no pending WAL or shadow artifacts, treating every byte as read-only. It MUST refuse pending artifacts and MUST NOT mutate, repair, or rewrite index pages.

#### Scenario: Fixture index lookup
- **WHEN** an index lookup opens a validated clean fixture database
- **THEN** it produces results with the F0/F1 validation prerequisites passed

#### Scenario: Pending artifacts block index reads
- **WHEN** an active WAL, frozen WAL, or shadow artifact is present beside the database
- **THEN** the index load refuses without mutation, consistent with the W0 open-refusal contract

#### Scenario: Index reads leave the file unchanged
- **WHEN** any lookup, rebuild, inspection, or failing index read completes over a fixture database
- **THEN** the database file hash equals its manifest value

### Requirement: Native hash layout validation
The system SHALL decode a primary hash index's eight-byte storage info, two sub-index header pages, disk-array collection pages, page-index pages, and aligned slot records using verified v0.22.1 geometry. It MUST validate sub-index levels, slot counts, entry counts, page ranges, and key widths before publishing the index, and MUST validate each probed slot's validity mask, fingerprints, chain links, and key width before publishing a result.

#### Scenario: Valid hash fixture
- **WHEN** a fixture primary hash index is opened
- **THEN** its sub-index headers, disk arrays, slot geometry, entry counts, and probed slot contents validate before any lookup result is published

#### Scenario: Corrupt sub-index header
- **WHEN** a derived fixture sets an impossible level, split slot, or entry count
- **THEN** opening the index fails deterministically with the sub-index and source page

#### Scenario: Out-of-file slot page
- **WHEN** a page-index page names a slot page outside the file geometry
- **THEN** opening the index fails before any slot is decoded

#### Scenario: Corrupt probed slot
- **WHEN** a reachable slot carries an invalid validity mask, an out-of-range overflow link, or a key width inconsistent with the declaration
- **THEN** the probe fails deterministically before publishing a result and no fallback is substituted while the capability gate is open

### Requirement: Native hash probe semantics
A native hash lookup SHALL compute the pinned native hash, select the sub-index, slot, and fingerprint exactly as `v0.22.1` does, follow overflow chains with cycle and length bounds, compare keys with native equality, and apply visibility before returning an offset. A failed probe MUST publish no value. A `STRING` key missed under the current hash SHALL then be probed at its pre-0.21 string-hash positions exactly as `v0.22.1` does.

#### Scenario: Hash hit and miss
- **WHEN** a lookup probes a native hash index for an existing and then a missing key
- **THEN** the existing key returns its visible offset and the missing key returns a miss

#### Scenario: Overflow chain is followed
- **WHEN** the primary slot has no matching entry and an overflow chain exists
- **THEN** the chain is followed in native order until a matching visible entry or the chain end

#### Scenario: Corrupt chain is rejected
- **WHEN** an overflow link is out of range or forms a cycle
- **THEN** the lookup fails deterministically and no partial result is published

#### Scenario: Fingerprint collision does not match
- **WHEN** a slot entry has the requested fingerprint but a different key
- **THEN** the entry is skipped and the probe continues

#### Scenario: Key in the legacy sub-index is found
- **WHEN** a `STRING` key misses under the current hash and its pre-0.21 hash selects a different sub-index that holds the key in the slot chain of its current hash
- **THEN** the lookup returns that entry's visible offset, as native `v0.22.1` does

#### Scenario: Stale legacy slot fails loudly
- **WHEN** a `STRING` key misses under the current hash and is found by byte equality in the slot chain of its pre-0.21 hash
- **THEN** the lookup fails with the stable stale-index diagnostic carrying native's "Detected a stale string primary-key hash index entry" message, and no result is published

#### Scenario: Absent under both hashes
- **WHEN** a `STRING` key is absent under its current and its pre-0.21 hash
- **THEN** the lookup returns a miss, and keys of other types are never probed at a legacy position

### Requirement: Native ART layout validation
The system SHALL decode a v0.22.1 ART storage info of one page range plus exact tree size and walk the varint-prefixed tree grammar with checked prefix, offset, child-count, child-size, and total-size bounds. Legacy entry-list storage info and any unestablished node layout MUST be rejected as unsupported rather than guessed.

#### Scenario: Valid ART tree
- **WHEN** a fixture secondary ART index is opened
- **THEN** its page range, exact tree size, node grammar, and every consumed child size validate before publication

#### Scenario: Duplicate offsets are preserved
- **WHEN** one ART leaf carries more than one visible row offset
- **THEN** all of them are returned for equality and range lookup

#### Scenario: Truncated or overrun tree
- **WHEN** a child size, prefix length, offset count, or terminal stream position contradicts the declared tree size
- **THEN** opening or traversing the index fails deterministically without a guessed node

#### Scenario: Entry-list storage info is rejected
- **WHEN** an ART index's storage info is not exactly 16 bytes, as when native `v0.22.1` writes back the entry list of an index created by Ladybug 0.17
- **THEN** opening the index fails with the stable unsupported diagnostic for legacy ART storage, and no entry is decoded or published

### Requirement: Index fixture provenance and coverage
The fixture manifest SHALL record the released v0.22.1 oracle asset URL and SHA-256, platform, generator and checker commands, expected lookup results, hashes, and a required-case checklist covering hash headers/slots/chains, ART single/multi-node trees, duplicate keys, key types, and negative mutations. Missing coverage or a hash mismatch MUST fail before index tests run.

#### Scenario: Manifest is verified
- **WHEN** index compatibility tests run
- **THEN** every consumed fixture has provenance, expected facts, and a matching hash

#### Scenario: Missing coverage fails
- **WHEN** a required index case is absent from the corpus or unused by a test
- **THEN** fixture verification fails before the index capability is advertised

#### Scenario: Hash mismatch is rejected
- **WHEN** a fixture file differs from its manifest hash
- **THEN** verification fails before any index test uses it

#### Scenario: Key edge cases covered
- **WHEN** fixture coverage is checked
- **THEN** the corpus includes negative and minimum `INT64` ART keys, `0x01`-escaped string keys, a one-key tree, and a multi-page ART
