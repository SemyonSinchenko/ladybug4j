## ADDED Requirements

### Requirement: Dense row spans decode once
When the ascending data rows at which a projected fixed-width relationship property decodes for one batch lie at most 16 rows apart, the scan SHALL decode the span from the first to the last of those rows once into decode scratch, at most 4,096 rows per span, and gather the selected rows' values and validity into the output; runs of consecutive rows SHALL keep decoding straight into the output. The rows between the selected ones SHALL be counted as decoded values and scratch bytes, and the gathered bytes as `DECODE` copies. The output values and validity SHALL equal a decode of each selected row on its own.

#### Scenario: Fixture columns at every density
- **WHEN** every fixed-width column of the native node-scan fixtures (every integer width, ALP doubles and floats with exceptions, 128-bit integers and decimals, every timestamp unit, constant and uncompressed bodies, nulls, several segments) decodes ascending rows kept at densities from 1 % to 100 % and at strides 2, 16 and 17
- **THEN** the values and validity equal those of a decode of each row on its own

#### Scenario: Survivors of a predicate decode through spans
- **WHEN** a scan predicate keeps every other row of each steady-state batch
- **THEN** the projected property decodes at the survivors through spans, with `DECODE` copies counted, no native allocation and no heap array per batch

### Requirement: Adjacent lists expand as one neighbour run
When the lists of consecutive served parents of a batch are adjacent (each starts at the data row where the previous one ends), fit the batch together, and every row of the group is emitted (no row versions and no enabled neighbour mask), the scan SHALL decode their neighbour IDs as one codec run and derive each parent's prefix offset from its list length. Served parents, prefix offsets, children, neighbour IDs, relationship IDs and failures SHALL equal those of serving each list on its own.

#### Scenario: Short adjacent lists across batches
- **WHEN** about 2,000 bound parents with lists of zero to four rows, two of them duplicated, are served over several batches
- **THEN** the packed output equals the authored lists in bound order, every served parent has rows, and the scan takes fewer page pins than a quarter of the served lists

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
- **WHEN** a projected relationship property uses a type whose value body this stage does not decode, such as `UUID`
- **THEN** opening the scan fails with the stable unsupported-feature diagnostic before reading pages
