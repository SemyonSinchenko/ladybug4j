package io.github.semyonsinchenko.ladybug4j.codegen;

import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.call;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.computed;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.literal;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.projection;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.ref;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.region;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.source;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluationException;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.RegionHarness;
import io.github.semyonsinchenko.ladybug4j.processor.StageBindings;
import java.lang.classfile.CodeElement;
import java.lang.classfile.Instruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Fused CASE regions: branch-free selects, guarded branches, and the scalar error order. */
class CaseStageTest {

  /** Chunk 0: INT64 x and the INT64 output slot 1. */
  private static final List<RegionHarness.ChunkSpec> CHUNKS =
      List.of(
          new RegionHarness.ChunkSpec(
              false, List.of(LogicalTypeId.INT64, LogicalTypeId.INT64), List.of(1), false));

  private static ExpressionDescription x() {
    return ref(LogicalTypeId.INT64, 0, 0);
  }

  private static ExpressionDescription int64(long value) {
    return literal(LogicalTypeId.INT64, value);
  }

  private static ExpressionDescription.Case caseOf(
      List<ExpressionDescription> whens,
      List<ExpressionDescription> thens,
      ExpressionDescription otherwise) {
    return new ExpressionDescription.Case(whens, thens, otherwise, LogicalType.INT64, source("c"));
  }

  private static ExpressionStageRegion projecting(ExpressionDescription description) {
    return region(projection(1, computed(description, 0, 1, false)));
  }

  private static RegionHarness.Batch batch(SelectionForm form, Long... x) {
    int[] positions = new int[x.length];
    for (int i = 0; i < positions.length; i++) {
      positions[i] = i;
    }
    return new RegionHarness.Batch(
        List.of(
            new RegionHarness.ChunkBatch(
                x.length, 0, form, positions, 0, new Object[][] {x, new Object[x.length]})));
  }

  private static RegionHarness.Run[] run(ExpressionStageRegion region, RegionHarness.Batch batch) {
    RegionHarness.Spec spec =
        new RegionHarness.Spec(region, CHUNKS, List.of(batch), List.of(new DataPos(0, 1)));
    RegionCompilation compiled = TestStages.compile(region);
    return new RegionHarness.Run[] {
      RegionHarness.run(spec, StageBindings.NONE, 1),
      RegionHarness.run(spec, TestStages.bind(compiled), 1)
    };
  }

  /**
   * The instructions of the region's run methods between the WHEN's definition call and the end:
   * each entry is an opcode name or the definition method an {@code invokestatic} calls.
   */
  private static List<String> afterTheWhen(ExpressionStageRegion region, String when) {
    List<String> out = new ArrayList<>();
    boolean seen = false;
    for (CodeElement element : ClassShapes.runInstructions(ClassShapes.bytes(region))) {
      if (element instanceof InvokeInstruction invoke) {
        String name = invoke.name().stringValue();
        seen |= name.equals(when);
        if (seen) {
          out.add(name);
        }
      } else if (seen && element instanceof Instruction instruction) {
        out.add(instruction.opcode().name());
      }
    }
    return out;
  }

  /**
   * Whether a conditional branch lies between the WHEN's call and the first call of {@code then}.
   */
  private static boolean branchesBefore(ExpressionStageRegion region, String when, String then) {
    List<String> after = afterTheWhen(region, when);
    int call = after.indexOf(then);
    assertTrue(call >= 0, then + " is not called after " + when + ": " + after);
    for (String instruction : after.subList(0, call)) {
      if (instruction.startsWith("IF")) {
        return true;
      }
    }
    return false;
  }

  @Test
  void branchFreeSelectComputesEveryBranchUnguarded() {
    ExpressionStageRegion region =
        projecting(caseOf(List.of(call("GREATER_THAN", x(), int64(0))), List.of(x()), int64(0)));
    // Branch-free: every branch value is computed before the CASE selects, so the THEN's and
    // ELSE's values exist before the WHEN's comparison is tested.
    StageIR ir = StageIRBuilder.build(region);
    StageIR.Node caseNode = ir.nodes().getLast();
    assertEquals(StageIR.Op.CASE, caseNode.op());
    assertFalse(ir.guardedCase(caseNode));
    for (SelectionForm form : SelectionForm.values()) {
      RegionHarness.Run[] runs = run(region, batch(form, 5L, -3L, null, 0L, 7L));
      assertNull(runs[1].failure(), () -> String.valueOf(runs[1].failure()));
      assertEquals(runs[0].snapshots(), runs[1].snapshots());
      assertTrue(runs[1].profile().get(QueryProfile.Metric.GENERATED_BATCHES, 1) > 0);
    }
  }

  @Test
  void guardedFallibleBranchNeverDividesByZero() {
    ExpressionStageRegion region =
        projecting(
            caseOf(
                List.of(call("EQUALS", x(), int64(0))),
                List.of(int64(0)),
                call("/", int64(10), x())));
    // Guarded: the division is called only behind the branch on the WHEN's result.
    assertTrue(branchesBefore(region, "equalsInt64", "divide"));
    for (SelectionForm form : SelectionForm.values()) {
      RegionHarness.Run[] runs = run(region, batch(form, 1L, 0L, 5L, null, 0L));
      assertNull(runs[0].failure(), () -> String.valueOf(runs[0].failure()));
      assertNull(runs[1].failure(), () -> String.valueOf(runs[1].failure()));
      assertEquals(runs[0].snapshots(), runs[1].snapshots());
      assertTrue(runs[1].profile().get(QueryProfile.Metric.GENERATED_BATCHES, 1) > 0);
    }
  }

  /**
   * The first alternative's THEN fails at row 9 (10 / 0); the ELSE overflows at row 2. The row
   * reference evaluates the THEN's rows before the ELSE's, so row 9 is the error of every backend.
   */
  @Test
  void fusedCaseErrorsFollowTheRowReference() {
    Long[] values = new Long[12];
    for (int i = 0; i < values.length; i++) {
      values[i] = (long) i + 1;
    }
    values[9] = 0L;
    values[2] = -2L;
    ExpressionStageRegion region =
        projecting(
            caseOf(
                List.of(call("GREATER_THAN_EQUALS", x(), int64(0))),
                List.of(call("/", int64(10), x())),
                call("*", x(), int64(Long.MAX_VALUE))));
    assertFirstError(region, values, 9, "Divide by zero.");
    // Without the zero divisor the ELSE's overflow at row 2 is the first error.
    values[9] = 10L;
    assertFirstError(region, values, 2, "is not within INT64 range.");
  }

  private static void assertFirstError(
      ExpressionStageRegion region, Long[] values, int row, String message) {
    RegionHarness.Run[] runs = run(region, batch(SelectionForm.ALL, values));
    assertNotNull(runs[0].failure());
    assertNotNull(runs[1].failure());
    ExpressionEvaluationException scalar =
        assertInstanceOf(ExpressionEvaluationException.class, runs[0].failure().getCause());
    ExpressionEvaluationException generated =
        assertInstanceOf(ExpressionEvaluationException.class, runs[1].failure().getCause());
    assertEquals(row, scalar.row());
    assertEquals(row, generated.row());
    assertTrue(scalar.getMessage().contains(message), scalar.getMessage());
    assertEquals(scalar.getMessage(), generated.getMessage());
  }

  @Test
  void nestedGuardedCaseRunsOnlyItsOwnRows() {
    ExpressionDescription inner =
        caseOf(
            List.of(call("GREATER_THAN", x(), int64(0))),
            List.of(call("/", int64(10), x())),
            call("NEGATE", call("/", int64(10), x())));
    ExpressionStageRegion region =
        projecting(caseOf(List.of(call("NOT_EQUALS", x(), int64(0))), List.of(inner), int64(0)));
    for (SelectionForm form : SelectionForm.values()) {
      RegionHarness.Run[] runs = run(region, batch(form, 0L, 2L, -4L, 0L, null, 5L));
      assertNull(runs[1].failure(), () -> String.valueOf(runs[1].failure()));
      assertEquals(runs[0].snapshots(), runs[1].snapshots());
      assertTrue(runs[1].profile().get(QueryProfile.Metric.GENERATED_BATCHES, 1) > 0);
    }
  }

  /** A STRING CASE over constants only is a choice of constants, with no CASE of strings. */
  @Test
  void aStringConstantResultIsAChoiceOfConstants() {
    ExpressionStageRegion region =
        projecting(
            new ExpressionDescription.Case(
                List.of(call("GREATER_THAN", x(), int64(0))),
                List.of(TestRegions.string("pos")),
                TestRegions.string("neg"),
                LogicalType.STRING,
                source("s")));
    StageIR ir = StageIRBuilder.build(region);
    StageIR.Node node = ir.nodes().getLast();
    assertEquals(StageIR.Op.CASE, node.op());
    assertEquals(LogicalTypeId.INT32, node.logicalType().id());
    assertTrue(ir.writes().getFirst().strings(), ir.canonical());
    assertEquals(NodeClass.SCALAR_LANE, Capabilities.classify(ir, node).nodeClass());
  }

  /** A STRING CASE that returns a column still needs a CASE of strings, which stays scalar. */
  @Test
  void aStringColumnResultRunsScalarWithItsReason() {
    ExpressionStageRegion region =
        projecting(
            new ExpressionDescription.Case(
                List.of(call("GREATER_THAN", x(), int64(0))),
                List.of(ref(LogicalTypeId.STRING, 0, 2)),
                TestRegions.string("neg"),
                LogicalType.STRING,
                source("s")));
    assertEquals("CASE result is not fixed-width", caseReason(region));
  }

  /** A later step that reads a string choice's target reads the STRING CASE, which stays scalar. */
  @Test
  void aStepReadingAStringChoiceRunsScalarWithItsReason() {
    ExpressionDescription.Case choice =
        new ExpressionDescription.Case(
            List.of(call("GREATER_THAN", x(), int64(0))),
            List.of(TestRegions.string("pos")),
            TestRegions.string("neg"),
            LogicalType.STRING,
            source("s"));
    ExpressionStageRegion region =
        region(
            projection(1, computed(choice, 0, 1, false)),
            TestRegions.filter(
                2, call("EQUALS", ref(LogicalTypeId.STRING, 0, 1), TestRegions.string("pos")), 0));
    StageIR ir = StageIRBuilder.build(region);
    StageIR.Node caseOfStrings = null;
    for (StageIR.Node node : ir.nodes()) {
      if (node.op() == StageIR.Op.CASE && node.logicalType().id() == LogicalTypeId.STRING) {
        caseOfStrings = node;
      }
    }
    assertNotNull(caseOfStrings, ir.canonical());
    Capabilities.Classification classification = Capabilities.classify(ir, caseOfStrings);
    assertEquals(NodeClass.UNSUPPORTED, classification.nodeClass());
    assertEquals("CASE result is not fixed-width", classification.reason());
  }

  @Test
  void anInternalIdResultRunsScalarWithItsReason() {
    ExpressionDescription id = ref(LogicalTypeId.INTERNAL_ID, 0, 2);
    ExpressionStageRegion region =
        projecting(
            new ExpressionDescription.Case(
                List.of(call("GREATER_THAN", x(), int64(0))),
                List.of(id),
                id,
                LogicalType.INTERNAL_ID,
                source("i")));
    assertEquals(
        "CASE result is an internal ID, which generated stages do not write", caseReason(region));
  }

  /** {@code 10 / 0} is flat, so it would run once per batch, outside the rows of its branch. */
  @Test
  void aFallibleFlatBranchNodeRunsScalarWithItsReason() {
    ExpressionStageRegion region =
        projecting(
            caseOf(
                List.of(call("GREATER_THAN", x(), int64(0))),
                List.of(call("/", int64(10), int64(0))),
                x()));
    assertEquals("CASE branch can fail outside the rows it produces", caseReason(region));
  }

  private static String caseReason(ExpressionStageRegion region) {
    StageIR ir = StageIRBuilder.build(region);
    StageIR.Node node = ir.nodes().getLast();
    assertEquals(StageIR.Op.CASE, node.op(), ir.canonical());
    Capabilities.Classification classification = Capabilities.classify(ir, node);
    assertEquals(NodeClass.UNSUPPORTED, classification.nodeClass());
    return classification.reason();
  }
}
