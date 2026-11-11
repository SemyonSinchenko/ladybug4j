# Spec Delta

## ADDED Requirements

### Requirement: Floating relationship properties
Projected `FLOAT` and `DOUBLE` relationship properties SHALL decode from uncompressed, constant and ALP segments with the same decoding as node property columns, bit for bit. CSR offset and length header columns SHALL still reject an ALP segment before any page is read.

#### Scenario: ALP relationship property
- **WHEN** a fixture relationship table whose `DOUBLE` and `FLOAT` properties native stored as ALP segments, with exceptions and nulls, is expanded and its properties projected
- **THEN** every projected value, bit pattern and null marker equals the native oracle's result

#### Scenario: ALP header stays rejected
- **WHEN** a derived negative fixture declares ALP for a CSR header column
- **THEN** opening the relationship scan fails with the existing unsupported-codec diagnostic before any page is read
