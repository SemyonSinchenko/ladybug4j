## MODIFIED Requirements

### Requirement: Plain Java generated stage classes
Fused stages and build-time kernels SHALL be plain Java: no Vector API type, species, or mask SHALL appear in the build-time kernels' source or in the constant pool of a fused stage's class. A generated stage SHALL be one class per region. A Vector API kernel SHALL be added only as a separate hand-written kernel with a decision record; a compiled stage MAY call such a kernel of `codegen.runtime` as one of its loop flavours (change 151.3).

#### Scenario: No Vector API in generated code
- **WHEN** the class bytes of the fused stages of the codegen test regions and every build-time kernel source are scanned
- **THEN** none references `jdk.incubator.vector`

## ADDED Requirements

### Requirement: Compare-to-bitmask flavour
A compiled filter stage whose rows run is one signed comparison of a plain 32- or 64-bit column with a constant SHALL evaluate each whole 64-row word of an `ALL` batch with the `VectorFlavors` compare kernel, as one result word ANDed once with the validity and selection words; partial words and other selections SHALL use the stage's scalar loops. Results, validity and selection SHALL equal the scalar evaluators'.

#### Scenario: Flavour equals scalar and forced scalar
- **WHEN** every comparison of an `INT64` or `INT32` column with a constant, in either operand order, runs over every selection form, tails, word edges, sliced bases and nulls, with the flavour and in the forced scalar mode
- **THEN** both equal the scalar evaluators, the flavour evaluates whole words only, and the forced scalar mode never runs it

#### Scenario: Rows per flavour
- **WHEN** a compiled filter stage runs a dense batch of whole words with the flavour
- **THEN** the profile's flavour-row counter of the region counts those rows in multiples of 64

### Requirement: Forced scalar flavour mode
The `SCALAR_FLAVORS` test mode of `CodegenOptions.Fault` SHALL compile every stage without Vector API flavours, SHALL be part of the stage cache key, and SHALL be selectable in the benchmark runner as the engine option `codegen.vectorFlavors=false`.

#### Scenario: Forced mode is part of the key
- **WHEN** the stage cache key of one region is computed with and without the forced scalar mode
- **THEN** the two keys differ
