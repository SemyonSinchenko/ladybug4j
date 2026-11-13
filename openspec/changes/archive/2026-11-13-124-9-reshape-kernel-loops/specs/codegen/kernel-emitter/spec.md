# Spec Delta

## MODIFIED Requirements

### Requirement: Build-time generated interpreter kernels
The scalar evaluators SHALL run each scalar overload through a kernel generated at build time from its definition: one class per (operation, physical input types). The kernel SHALL dispatch once per batch on exact batch facts (each operand's flatness and may-have-nulls flag, and the selection form) to a loop chosen for them: a counted dense loop that reads final local segments with linear addressing, or, for combinations the generator does not specialize, a per-row loop over the selected positions. Every loop SHALL write Boolean and validity outputs one 64-bit word at a time and, for a Boolean kernel used as a filter, SHALL write the selection in the same pass. The kernel's Javadoc SHALL record which combinations have a dense loop. The interpreter SHALL contain no hand-written per-operation batch loop.

#### Scenario: Interpreter kernels are generated
- **WHEN** the expression module is built from a clean checkout
- **THEN** every implemented scalar overload's kernel class is a generated build output, and no main source file of the expression module contains a per-operation batch loop

#### Scenario: Same native results
- **WHEN** each implemented function is evaluated over the native expression fixture values through the scalar evaluators
- **THEN** every value and null equals the captured native result

#### Scenario: One-pass filter loop
- **WHEN** the generated `INT64` less-than kernel filters an unflat column against a flat constant over an `ALL` selection
- **THEN** it writes the surviving positions in one pass without a separate Boolean vector or selection pass, and the result equals the row reference evaluator's

#### Scenario: Every fact combination agrees
- **WHEN** each implemented scalar overload is evaluated over every combination of operand flatness, nulls, and selection form, with tails of 0, 1, and 63 rows and an unaligned sliced base
- **THEN** every value, null, selection, and error equals the row reference evaluator's

### Requirement: Plain Java generated stages
Fused stages and build-time kernels SHALL be plain Java: no Vector API type, species, or mask SHALL appear in their source. A generated stage SHALL be one class per region whose loops are chosen once per batch from exact batch facts; a choice by density, statistics, or any estimate SHALL NOT exist. A Vector API kernel SHALL be added only as a separate hand-written kernel with a decision record.

#### Scenario: No Vector API in generated source
- **WHEN** the fused stages of the codegen test regions and every build-time kernel source are scanned
- **THEN** none references `jdk.incubator.vector`

#### Scenario: One form per region
- **WHEN** a fused filter region runs over a dense `ALL` batch and then over a sparse `BITMASK` batch
- **THEN** both batches run loops of the same generated region class, each chosen from the batch's exact facts and not from its density, and the results equal the scalar evaluators'
