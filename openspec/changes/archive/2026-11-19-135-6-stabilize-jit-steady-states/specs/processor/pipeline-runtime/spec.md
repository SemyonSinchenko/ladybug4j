# Spec Delta

## ADDED Requirements

### Requirement: Hot operator loops compile to bounded code
A per-row or per-entry loop of the hash table's entry append (`HashTable$WorkerPartitions.appendEntries`) and of the dense dictionary range resolution (`Column.resolveDenseRanges`) SHALL live in a small method of its own, with rare paths in separate methods, so that C2 never compiles the enclosing method on stack replacement with the profile seen early in warm-up, and every C2 version of a loop method stays within a recorded size bound.

#### Scenario: Compiled size guard
- **WHEN** the guard test runs its recorded small and large input profiles in a fresh JVM until C2 compiles the loop methods
- **THEN** neither enclosing method has an on-stack-replacement compilation at any tier, and every C2 version of a loop method stays within the recorded size bound
