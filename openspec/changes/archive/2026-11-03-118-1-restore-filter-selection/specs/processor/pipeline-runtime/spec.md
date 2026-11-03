# Spec Delta

## ADDED Requirements

### Requirement: Selection refinement is undone before the next pull
The predicate filter and the node-label filter SHALL restore the selection of the unflat group they refine to the one their input published before pulling the input again, as native `v0.22.1` `SelVectorOverWriter` does. A batch an upstream flatten re-emits under several flat tuples is filtered against its full input selection for each tuple. The restore keeps the input's selection form.

#### Scenario: Filter across a flattened sibling group
- **WHEN** `MATCH (a:del)<-[:dr]-(m:del)-[:dr]->(b:del) WHERE a <> b RETURN count(*)` runs over the `csr-scan/csr-deletes-db` fixture, whose live out-degrees are 6, 2, 1, 1 and 2
- **THEN** it returns `34`, the native count, and the same pattern with `WHERE a.id < b.id` returns `17`, the hand count (the sum of d(d−1)/2)

#### Scenario: Re-emitted batch in every selection form
- **WHEN** a filter receives the same unflat batch three times under different flat tuples, with the batch's selection `ALL`, `INDEXED`, or `BITMASK`
- **THEN** each output selection equals the predicate applied to the full input selection for that tuple, in the input's form, and the input selection is intact before each pull

#### Scenario: Node-label filter under a flatten
- **WHEN** a node-label filter refines an unflat group that its input re-emits under several flat tuples
- **THEN** each tuple sees every input row of the group whose table matches

#### Scenario: Steady-state allocation
- **WHEN** a filter restores and saves a selection for every batch of a steady-state run
- **THEN** the per-thread allocated bytes stay within the per-batch budget of the hot-path rules
