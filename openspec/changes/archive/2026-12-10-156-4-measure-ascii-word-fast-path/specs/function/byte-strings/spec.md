## ADDED Requirements

### Requirement: Word-wise ASCII runs
The string functions SHALL find ASCII runs eight bytes at a time, from one unaligned little-endian 64-bit load per word, for the ASCII prefix scans of the grapheme functions and `SIZE`; `LOWER` and `UPPER` SHALL copy each ASCII run of a value once and case-map it eight bytes at a time. Both SHALL give exactly the byte-wise results: the same scan lengths, including native's observable ASCII fast path, and the same bytes. The word-wise path SHALL be kept only while a JMH measurement shows it faster than the byte-wise loop it replaced.

#### Scenario: Word-wise equals byte-wise
- **WHEN** every ASCII byte, every run length from 0 to 40 and every start offset within a word are case-mapped, and a run is scanned with its first non-ASCII byte at every position of a word and one just past its end
- **THEN** the word-wise mapping equals the byte-wise mapping, and the scan stops at the first non-ASCII byte inside the range

#### Scenario: Native values keep
- **WHEN** change 156's string function tests run
- **THEN** every value and error is unchanged
