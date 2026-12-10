## MODIFIED Requirements

### Requirement: Projected relationship properties
The system SHALL decode only projected relationship property columns for surviving children, MUST preserve property nulls, and MUST NOT open or decode unprojected columns. Rows between survivors that a dense row span covers MAY be decoded with them ("Dense row spans decode once") and are counted as decoded values. A projected logical/physical pairing without a decodable value body MUST fail before page reads.

#### Scenario: Property projection skips unprojected columns
- **WHEN** a scan projects one relationship property of a multi-property table
- **THEN** the counters show zero pages and zero values read for unprojected columns

#### Scenario: Null relationship property is preserved
- **WHEN** a projected fixed-width or string relationship property is null for a relationship
- **THEN** the output vector marks that child null without reading bytes for a null string

#### Scenario: Unsupported property body is rejected
- **WHEN** a projected relationship property uses a type whose value body this stage does not decode, such as `POINTER`
- **THEN** opening the scan fails with the stable unsupported-feature diagnostic before reading pages

