# Spec Delta

## MODIFIED Requirements

### Requirement: Projected relationship properties
The system SHALL decode only projected relationship property columns for surviving children, MUST preserve property nulls, and MUST NOT open or decode unprojected columns. A projected logical/physical pairing without a decodable value body MUST fail before page reads.

#### Scenario: Property projection skips unprojected columns
- **WHEN** a scan projects one relationship property of a multi-property table
- **THEN** the counters show zero pages and zero values read for unprojected columns

#### Scenario: Null relationship property is preserved
- **WHEN** a projected fixed-width or string relationship property is null for a relationship
- **THEN** the output vector marks that child null without reading bytes for a null string

#### Scenario: Unsupported property body is rejected
- **WHEN** a projected relationship property uses a type whose value body this stage does not decode, such as `UUID`
- **THEN** opening the scan fails with the stable unsupported-feature diagnostic before reading pages

### Requirement: Unsupported relationship property placeholders
Relationship-property predicate evaluation, predicate-filtered counts, nested relationship property types, and unsupported property codecs SHALL remain deterministic placeholders that fail with the stable unsupported-feature diagnostic before reading pages.

#### Scenario: Unsupported property behavior fails deterministically
- **WHEN** a caller requests a relationship-property predicate, predicate-filtered count, nested property, or unsupported codec
- **THEN** the call fails with the stable diagnostic before any property page is read

## ADDED Requirements

### Requirement: Timestamp relationship properties
Projected relationship properties of every timestamp type SHALL decode with the same decoding as node property columns. CSR offset and length header columns SHALL keep their existing codec admission.

#### Scenario: Timestamp relationship properties
- **WHEN** a fixture relationship table with a property of each timestamp type, with nulls and a bit-packed segment, is expanded and its properties projected
- **THEN** every projected value and null marker equals the native oracle's result

#### Scenario: Existing timestamp property
- **WHEN** the `csr-scan-db` relationship property `knows.ts` is projected
- **THEN** it decodes to the values of native's capture `knows-timestamp-list-1`, and the coverage case that recorded it as a placeholder is replaced by a decoding case
