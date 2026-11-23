## MODIFIED Requirements

### Requirement: Hot kernel loops keep rare paths out of the loop
A generated dense kernel loop and every helper inlined into it SHALL contain no branch that depends on the batch end, the end of a buffer, or another fact that changes once per batch; such work SHALL run once, before or after the loop, in a separate method. A test SHALL run steady-state dense loops of representative kernels in a fresh JVM and fail when a kernel method or a bitmap helper is deoptimized more than twice after warm-up. The fresh JVM SHALL compile in the foreground (`-Xbatch`), so every compilation and every trap happens at the same invocation count however busy the machine is, and a compilation that machine load delays never lands after the fixed warm-up.

#### Scenario: Last bitmap word
- **WHEN** a dense loop processes a batch whose row count is not a multiple of 64
- **THEN** no word load or store inside the loop takes a byte-wise path: the loop runs only when every bitmap it reads or writes a word at a time is padded through the batch's last row, which is checked once before the loop, and a batch over an unpadded foreign bitmap runs the per-row loops

#### Scenario: No recompilation storm
- **WHEN** the guard test warms INT64 and DOUBLE compare kernels with and without nulls over `ALL` and `BITMASK` selections
- **THEN** no kernel method or bitmap helper is deoptimized more than twice after warm-up

