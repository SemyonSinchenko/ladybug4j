# Spec Delta

## ADDED Requirements

### Requirement: Column segments shared across scans
A node scan SHALL take the decoded segments of each flat column chunk from a structure built once per chunk per open database and shared by every scan. The segments are their boundaries, codecs, and validation. A segment SHALL hold no scan state: the scan passes its page pins and metrics to each decode. Opening a chunked group over shared segments SHALL allocate only the column reader, not a segment, codec, or list per segment.

#### Scenario: Second open of a column
- **WHEN** a column chunk is opened a second time by a scan of the same database
- **THEN** it returns the same segment objects as the first open, and the open allocates no more than one column reader's heap

#### Scenario: Same rows
- **WHEN** a table of several node groups is scanned twice over shared segments
- **THEN** both scans decode the same rows
