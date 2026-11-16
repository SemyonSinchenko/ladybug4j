# Spec Delta

## ADDED Requirements

### Requirement: One-row node lookup
A node table scan SHALL read the single row at a node offset, as native `v0.22.1` `NodeTable::lookup` does: it decodes the row's projected columns at that one position, and no other row of the offset's window. It SHALL apply committed visibility, return no row for a row that is not visible, ignore the scan's semi mask and row filter, and leave the opened range unchanged. An offset outside the table and a closed scan SHALL be rejected before any page access. The primary-key lookup operator SHALL read each resolved key's properties through it, so its per-key cost does not grow with the window.

#### Scenario: Lookup equals the scanned row
- **WHEN** a scan looks up offsets in descending order across windows and node groups of a table with deleted rows
- **THEN** each visible offset yields exactly the sequential scan's row of that offset, each deleted offset yields no row, and an opened range still emits its rows afterwards

#### Scenario: Tag names of a person's interests
- **WHEN** a query extends from persons over `hasInterest` and returns `t.name`, which native plans as `QUERY_PRIMARY_KEY_LOOKUP` on `Tag` keyed by `t._ID`
- **THEN** the plan keeps that lookup, and every key decodes only its own row of `t.name`

#### Scenario: In-memory lookup conformance
- **WHEN** the native-backed and the in-memory source of one fixture table look up the same offsets
- **THEN** both return the same visibility and the same rows
