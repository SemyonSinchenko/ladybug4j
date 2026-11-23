## MODIFIED Requirements

### Requirement: Measured string decode strategy
The string decode strategy of node and relationship scans SHALL be the offsets-and-data layout, chosen by the recorded measurement of change 133 against the dictionary, view and bulk-copy alternatives. Every result batch SHALL own its string bytes and stay independent of mapped pages.

#### Scenario: Batch outlives the pages
- **WHEN** a string column is scanned into a batch and the pages it was decoded from are evicted
- **THEN** every value of the batch still reads its original bytes after other pages have been loaded into the freed frames

#### Scenario: Exported batch outlives the pages
- **WHEN** a string column is exported to the client as Arrow arrays that the client has not imported yet, and the pages the arrays were decoded from are evicted and their frames refilled with other pages
- **THEN** importing the arrays reads every original value from the Arrow buffers
