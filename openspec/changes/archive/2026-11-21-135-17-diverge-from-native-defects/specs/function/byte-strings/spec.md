## MODIFIED Requirements

### Requirement: Scalar byte-oracle kernels
The system SHALL implement scalar byte kernels for case-sensitive equality, inequality, byte length, string hashing, and `CONTAINS` with native v0.22.1 byte semantics and null handling, except that `CONTAINS` with an empty needle SHALL be true for every non-null value. The empty-needle rule is a recorded divergence from native `v0.22.1` (corpus intent `beyond-native`), whose `Find::operation` overwrites the result with false. Behavior SHALL otherwise be byte-exact against native fixtures for stored string bytes and against committed pure-JVM byte cases for invalid UTF-8 sequences that the native oracle cannot ingest.

#### Scenario: Kernel outputs match native fixtures
- **WHEN** equality, containment, and hash kernels run over fixture values including ASCII, multibyte, empty, and long strings
- **THEN** every result matches the captured native oracle output byte-for-byte, except containment with an empty needle, where every non-null value is contained and the string-kernel manifest records native's false next to Ladybug4j's true

#### Scenario: Empty and over-length needles
- **WHEN** `CONTAINS` evaluates an empty needle over the empty string, an ASCII value and a multibyte value, and a needle longer than the haystack
- **THEN** the empty needle is contained in all three, the over-length needle is not contained, and a null operand gives null

#### Scenario: Hash block and tail structure
- **WHEN** the hash kernel runs on strings of one to 25 bytes
- **THEN** hashes match the native block scheme including the zero-extended partial tail block

#### Scenario: Null hash input
- **WHEN** the hash kernel evaluates a null string
- **THEN** it returns `NULL_HASH` without examining the byte range

#### Scenario: Invalid byte sequences follow pinned byte behavior
- **WHEN** kernels evaluate byte ranges that are not valid UTF-8
- **THEN** results follow the pinned pure-JVM byte semantics and no decoding error is invented at the kernel layer
