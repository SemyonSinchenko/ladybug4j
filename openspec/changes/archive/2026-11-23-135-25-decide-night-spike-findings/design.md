# Design

The maintainer decided the rows of the proposal table on 2026-11-23. Six rows were accepted as
recommended; two (the fused decode of change 135.21 and the code-generation backend of change 135.22)
stay open for discussion, each with a follow-up draft that the maintainer discusses before it is
implemented. No main-spec requirement changes in this change: every binding outcome is carried by a
follow-up change or by an edit of an existing draft, placed in the order table after change 151 and
before change 136:

| Change | Directory | Status |
|---|---|---|
| 151.1 | `151-1-switch-stages-to-classfile-backend` | for discussion (D4) |
| 151.2 | `151-2-tier-regions-by-measured-time` | accepted (D5, D7) |
| 151.3 | `151-3-add-vector-flavors-to-compiled-stages` | accepted (D6) |
| 151.4 | `151-4-choose-vector-capacity-per-pipeline` | accepted (D8) |
| 151.5 | `151-5-spike-decode-share-for-fused-decode` | for discussion (D3) |

Edited drafts: change 145.1 (D2) and change 136 (D7).

## D1. The extend predicate kernel is kept (135.16)

Decision: accepted as recommended. The generated extend predicate kernel stays for every owned
predicate stage, with the cuts of change 135.16 D4 (branch-free 64-row filter word, bulk copy of kept
positions, all-selected mask initialization).

Reason: by the gate rule (change 135.16 D5, D6) eager / interpreted is temporal medium 0.822, typed
extend 0.914 (`ed4`/`ed8` 0.75), fan-out 0.986, and the LDBC controls are within the two-state fork
noise (change / before 0.98-1.03 over fast-state forks). The per-row branch of the generated filter
loop, not frame binding (at most 1.7 % of the extend), was the cost change 135.2 saw.

Guidance kept for later gates: an LDBC control runs at least four forks per cell, or compares by fork
state, so that the two-state fork effect of changes 135.6-135.6.2 does not read as a regression.
Change 151.2's gate applies it.

## D2. Change 145.1 drops its generated-kernel non-goal (135.16)

Decision: accepted as recommended. Change 145.1's relation predicates (bound-side broadcast values in
owned extend predicates) may use the generated extend predicate path of change 135.16; the non-goal is
removed from its proposal.

Reason: the non-goal rested on change 135.2 D5 ("no win on today's predicates", attributed to frame
binding). Change 135.16 D3 measured binding at 0.13-0.26 us per window (at most 1.7 % of the extend)
and D6 found generated predicates winning at depth 4 and deeper (0.75) and on `CASE` scores (a08;
the AML cell `a10_aml_case_score` 0.285 of interpreted, change 135.21 D2). A relation predicate is a
deeper, arithmetic-heavy predicate of exactly that kind.

## D3. Fused decode in extend predicates: open for discussion (135.21)

Recommendation of change 135.21 D3: no follow-up now. Its numbers: L1 / eager temporal medium 1.005,
large 0.983 (one run), typed extend 1.035, fan-out 1.075; L2 / eager 1.008-1.294, up to 2.05 on
`d1024-filter-10` and 1.33 on `ed8-extend`.

Maintainer's position (open): the benchmark did not cover the cases where fusion could pay.

- Data size alone does not change the per-window economics: windows hold at most 2,048 rows and stay
  cache-resident, so temporal large repeating medium's ratios is expected, not evidence.
- Not measured: very low selectivity with several predicate-only columns (where skipping the column
  copy matters most), wide or expensive codecs (ALP, dictionary strings, wide decimals; the spike did
  not fuse ALP), and a fair L2: the spike's L2 unpacked one value at a time and repeated the unpack
  when two stages read one column, so it measured an implementation, not the idea.

Follow-up: change 151.5, a benchmark spike that maps the decode share of extend time over
selectivity {0.1, 1, 10, 50} % x predicate-only columns {1, 3, 6} x codec {narrow bit-packed, wide
bit-packed, ALP, dictionary string}, one AML-shaped query per cell. Its rule: if decode is under about
20 % of the extend in the realistic cells, fusion is closed with that evidence; otherwise L2 is rebuilt
with word-at-a-time unpack shared across stages, as a change of its own.

## D4. Code-generation backend: open for discussion (135.22)

Change 135.22 D2: Janino 120-170 ms per region, ClassFile 13-20 ms; C2 50-140 ms per generated class
on either backend; steady state equal (ClassFile / eager 0.976-1.024). Its prototype covered 272 of 352
unflat descriptors; 128-bit, flat, `CASE` and vector-flavor regions fell back to Janino. Change 135.22
D3 recommended keeping Janino unless latency to the first generated batch matters.

Maintainer's points (open):

- Native image: neither Janino nor ClassFile lets generated code run in a GraalVM native image (closed
  world, no runtime class definition). An interpreter-only native image needs the code-generation path
  unreachable or excluded at build time, whichever backend is chosen; the backend does not decide it.
- ClassFile (`java.lang.classfile`, final since JDK 24) removes a third-party compiler from the
  runtime and compiles about 9x faster, with equal steady state. With measured-time tiering (D5) the
  compile latency is paid on the queries that just crossed the budget, so a shorter compile shortens
  the interpreted tail of exactly those queries.
- User-defined functions (for example `CALL_UDF(column, outputType, body)` with a Java body) need a
  source compiler regardless of the stage backend. The shape that fits the kernel contract: compile
  the UDF once at registration into a static method with the per-value definition shape, and let both
  the interpreted kernels and fused stages call it. Candidate compilers: `javax.tools` (full Java,
  needs the `jdk.compiler` module, hundreds of milliseconds per registration, cached) or Janino (fast,
  a Java subset). A UDF is arbitrary code in the database process (no SecurityManager since JDK 24) and
  contradicts today's rule that no user text enters generated source (AGENTS.md "Generated code
  safety"; main spec `codegen/query-specific-simd` "Trusted generated source"), so it needs an explicit
  opt-in capability with its own requirement.
- The JDK AOT cache (Project Leyden) is the JDK route for startup time; it is independent of the stage
  backend.

Recommendation recorded: ClassFile for generated stages; a source compiler only when UDFs become a
change of their own. Follow-up: change 151.1 (for discussion), which closes the coverage gaps of the
prototype, removes the Janino dependency, and keeps UDFs and native image out of scope.

## D5. Tiering trigger by measured time (135.22)

Decision: accepted as recommended. The 10,000-batch constant of the adaptive compile trigger is
replaced by the region's measured interpreted time against a budget.

Reason (change 135.22 D2): adaptive / interpreted with the batch constant is temporal 0.800, typed
medium 0.982, LDBC SF1 1.245; with measured time (200 ms) 0.800, 0.983, 1.088; the 50 ms budget and
the sampled `cost` policy were worse on LDBC SF1 (1.191 for `cost`). On typed large, first-execution
time / interpreted is 1.102 for the constant and 1.034 for measured time. Break-even of a compile is
25,000-100,000 batches where the per-batch gain is positive, so a fixed batch count cannot fit shapes
whose per-batch cost differs by an order of magnitude. Follow-up: change 151.2, before change 136.

## D6. Vector API flavors in compiled stages (135.22)

Decision: accepted as recommended. Compiled (post-trigger) stages get Vector API flavors for
compare-to-bitmask and nullable `INT64` `+`, each with a decision record in
`docs/not-for-humans/kernel-decisions.md`. The generated scalar `DOUBLE` `+` uses the vector flavor or
stays interpreted.

Reason (change 135.22 D2): JMH grid against the interpreter 0.651 with vector flavors against 0.868
scalar-generated; compares 0.66, nullable `INT64` `+` 0.44; generated scalar `DOUBLE` `+` 1.55 (slower
than the interpreter), vector flavor 1.02; typed medium vector / eager 0.957, typed large 0.919.
Today's main spec forbids Vector API types in fused stages ("Plain Java generated stages"), so the
follow-up change 151.3 modifies that requirement. It follows change 151.1, since the flavors are
emitted by whichever backend that discussion keeps.

## D7. Change 136 proceeds, triggered by measured time (135.22)

Decision: accepted as recommended. Change 136 keeps its scope (generated stages for every hash,
aggregate and top-k operation); its stages are compiled when the measured-time trigger of change
151.2 fires, not eagerly for short queries.

Reason: each stage class costs 50-140 ms of C2 on either backend, and LDBC SF1 eager is 1.143 of
interpreted (change 135.22 D2): eager compiles lose on short queries. Change 136's proposal now names
change 151.2.

## D8. Vector capacity (135.23)

Decision: accepted as recommended. The default stays 2,048; a per-pipeline capacity is a follow-up.

Reason (change 135.23 D5, D6): against 2,048, LDBC SF1 1,024 0.857 and 16,384 1.714; SF0.1 0.935 and
1.796; typed medium 1.057 and 0.957; temporal 1.051 and 1.038; fan-out 0.978 and 0.947. No single
capacity wins everywhere, and 2,048 is within 7 % of the best for every cell set except LDBC SF1.
Pipelines that serve bound nodes from an extend or a lookup gain at 1,024; fixed-width scan, filter
and aggregate pipelines gain a little at 4,096-8,192. The two scan requirements that change 135.23
reworded ("at most the execution vector capacity (2,048 by default)") are accepted as they are.
Follow-up: change 151.4, a capacity chosen once per pipeline at mapping time from exact plan facts.
