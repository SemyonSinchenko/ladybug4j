package io.github.semyonsinchenko.ladybug4j.codegen;

import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.call;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.computed;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.filter;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.literal;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.projection;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.ref;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.region;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.string;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.model.ErrorBehavior;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.model.SideEffect;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Stage IR construction, validation, constant slots, and the canonical form. */
class StageIRTest {

  private static KernelDescriptor kernel(ScalarImplementation implementation, PhysicalTypeId type) {
    return KernelDescriptors.lookup(implementation, List.of(type, type)).orElseThrow();
  }

  private static StageIR.Node column(int id, int column, PhysicalTypeId type, int domain) {
    return new StageIR.Node(
        id,
        StageIR.Op.COLUMN,
        List.of(),
        null,
        -1,
        column,
        LogicalType.of(LogicalTypeId.ANY),
        type,
        true,
        domain == StageIR.FLAT ? StageIR.Encoding.FLAT : StageIR.Encoding.PLAIN,
        domain,
        ErrorBehavior.NEVER,
        SideEffect.NONE,
        TestRegions.source("c" + column),
        0,
        -1);
  }

  private static StageIR.Node greaterThan(int id, PhysicalTypeId type, int domain, int... inputs) {
    return new StageIR.Node(
        id,
        StageIR.Op.CALL,
        java.util.Arrays.stream(inputs).boxed().toList(),
        kernel(ScalarImplementation.GREATER_THAN, type),
        -1,
        -1,
        LogicalType.of(LogicalTypeId.BOOL),
        PhysicalTypeId.BOOL,
        true,
        StageIR.Encoding.PLAIN,
        domain,
        ErrorBehavior.NEVER,
        SideEffect.NONE,
        TestRegions.source("gt"),
        0,
        -1);
  }

  private static StageIR.Column plain(int chunk, int slot, PhysicalTypeId type) {
    return new StageIR.Column(
        new DataPos(chunk, slot),
        LogicalType.of(LogicalTypeId.ANY),
        type,
        true,
        StageIR.Encoding.PLAIN,
        chunk);
  }

  private static ExpressionStageRegion emptyRegion() {
    return new ExpressionStageRegion(List.of(), List.of(), List.of(), List.of(), Set.of());
  }

  private static StageIR.Node caseNode(int id, boolean nullable, int... inputs) {
    return new StageIR.Node(
        id,
        StageIR.Op.CASE,
        java.util.Arrays.stream(inputs).boxed().toList(),
        null,
        -1,
        -1,
        LogicalType.of(LogicalTypeId.INT64),
        PhysicalTypeId.INT64,
        nullable,
        StageIR.Encoding.PLAIN,
        0,
        ErrorBehavior.NEVER,
        SideEffect.NONE,
        TestRegions.source("case"),
        0,
        -1);
  }

  /** n0 = x, n1 = x > x, n2 = x > x, then {@code caseNode}. */
  private static StageIR caseIR(StageIR.Node caseNode) {
    return new StageIR(
        emptyRegion(),
        List.of(plain(0, 0, PhysicalTypeId.INT64)),
        List.of(
            column(0, 0, PhysicalTypeId.INT64, 0),
            greaterThan(1, PhysicalTypeId.INT64, 0, 0, 0),
            greaterThan(2, PhysicalTypeId.INT64, 0, 0, 0),
            caseNode),
        List.of(),
        List.of(),
        List.of());
  }

  private static void assertCaseRejected(StageIR.Node caseNode, String message) {
    IllegalStateException failure =
        assertThrows(IllegalStateException.class, () -> caseIR(caseNode));
    assertTrue(failure.getMessage().contains("n3 CASE"), failure.getMessage());
    assertTrue(failure.getMessage().contains(message), failure.getMessage());
  }

  @Test
  void validationRejectsMalformedCaseNodes() {
    // WHEN n1 THEN x WHEN n2 THEN x ELSE x is well formed.
    caseIR(caseNode(3, true, 1, 0, 2, 0, 0));
    assertCaseRejected(caseNode(3, true, 1, 0), "has 2 inputs, not alternatives and an ELSE");
    assertCaseRejected(caseNode(3, true, 0, 0, 0), "input 0 (n0");
    assertCaseRejected(caseNode(3, false, 1, 0, 0), "records nullable=false");
    // The second WHEN's nodes precede the first WHEN's: branches are not in CASE order.
    assertCaseRejected(caseNode(3, true, 2, 0, 1, 0, 0), "branch 2 holds n1 outside its range");
  }

  @Test
  void validationRejectsAComparisonOfInt64WithStringNamingTheNode() {
    IllegalStateException failure =
        assertThrows(
            IllegalStateException.class,
            () ->
                new StageIR(
                    emptyRegion(),
                    List.of(plain(0, 0, PhysicalTypeId.INT64), plain(0, 1, PhysicalTypeId.STRING)),
                    List.of(
                        column(0, 0, PhysicalTypeId.INT64, 0),
                        column(1, 1, PhysicalTypeId.STRING, 0),
                        greaterThan(2, PhysicalTypeId.INT64, 0, 0, 1)),
                    List.of(),
                    List.of(),
                    List.of()));
    assertTrue(failure.getMessage().contains("n2 GREATER_THAN"), failure.getMessage());
    assertTrue(failure.getMessage().contains("STRING"), failure.getMessage());
  }

  @Test
  void validationRejectsUnflatInputsOfTwoRowDomains() {
    IllegalStateException failure =
        assertThrows(
            IllegalStateException.class,
            () ->
                new StageIR(
                    emptyRegion(),
                    List.of(plain(0, 0, PhysicalTypeId.INT64), plain(1, 0, PhysicalTypeId.INT64)),
                    List.of(
                        column(0, 0, PhysicalTypeId.INT64, 0),
                        column(1, 1, PhysicalTypeId.INT64, 1),
                        greaterThan(2, PhysicalTypeId.INT64, 0, 0, 1)),
                    List.of(),
                    List.of(),
                    List.of()));
    assertTrue(failure.getMessage().contains("two row domains"), failure.getMessage());
  }

  @Test
  void validationRejectsALiteralReadingASlotOfTheWrongType() {
    StageIR.Node literal =
        new StageIR.Node(
            0,
            StageIR.Op.LITERAL,
            List.of(),
            null,
            0,
            -1,
            LogicalType.of(LogicalTypeId.INT64),
            PhysicalTypeId.INT64,
            true,
            StageIR.Encoding.FLAT,
            StageIR.FLAT,
            ErrorBehavior.NEVER,
            SideEffect.NONE,
            TestRegions.source("5"),
            0,
            -1);
    IllegalStateException failure =
        assertThrows(
            IllegalStateException.class,
            () ->
                new StageIR(
                    emptyRegion(),
                    List.of(),
                    List.of(literal),
                    List.of(),
                    List.of(),
                    List.of(new StageIR.Slot(StageIR.SlotType.UTF8, null))));
    assertTrue(failure.getMessage().contains("UTF8 slot"), failure.getMessage());
  }

  @Test
  void aFlatInputOfAnotherChunkIsABroadcastValueInTheUnflatRowDomain() {
    StageIR ir =
        StageIRBuilder.build(
            region(
                Set.of(1),
                filter(
                    1,
                    call("EQUALS", ref(LogicalTypeId.INT64, 0, 0), ref(LogicalTypeId.INT64, 1, 0)),
                    0)));
    assertEquals(List.of(0), ir.domains());
    assertEquals(StageIR.Encoding.PLAIN, ir.columns().get(0).encoding());
    assertEquals(StageIR.Encoding.FLAT, ir.columns().get(1).encoding());
    assertEquals(StageIR.FLAT, ir.columns().get(1).domain());
    StageIR.Node call = ir.nodes().get(2);
    assertEquals(0, call.domain());
    assertEquals(StageIR.Encoding.PLAIN, call.encoding());
  }

  @Test
  void everyValueRecordsItsValiditySourceAndColumnsTheirNullability() {
    StageIR ir = StageIRBuilder.build(benchmarkLike(5L, "Jamaica"));
    for (StageIR.Node node : ir.nodes()) {
      StageIR.ValiditySource expected =
          switch (node.op()) {
            case COLUMN -> StageIR.ValiditySource.INPUT_VALIDITY;
            case LITERAL, PARAMETER -> StageIR.ValiditySource.CONSTANT;
            case CALL ->
                node.kernel().implementation()
                        == io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation
                            .AND
                    ? StageIR.ValiditySource.KERNEL
                    : StageIR.ValiditySource.PROPAGATED;
            case CASE -> StageIR.ValiditySource.KERNEL;
            case UNSUPPORTED -> StageIR.ValiditySource.NONE;
          };
      assertEquals(expected, node.validitySource(), StageIR.name(node));
    }
    for (StageIR.Column column : ir.columns()) {
      assertTrue(column.nullable(), "plan schemas record no nullability: " + column);
    }
    assertTrue(ir.canonical().contains("PROPAGATED"), ir.canonical());
    assertTrue(ir.canonical().contains("KERNEL"), ir.canonical());
    assertTrue(ir.canonical().contains("INT64 nullable PLAIN"), ir.canonical());
  }

  @Test
  void regionsDifferingOnlyInLiteralValuesHaveEqualCanonicalForms() {
    StageIR five = StageIRBuilder.build(benchmarkLike(5L, "Jamaica"));
    StageIR seven = StageIRBuilder.build(benchmarkLike(7L, "\"); System.exit(1); //"));
    assertEquals(five.canonical(), seven.canonical());
    assertNotEquals(five.slots(), seven.slots());
    assertTrue(!five.canonical().contains("Jamaica") && !five.canonical().contains("5,"));
  }

  private static ExpressionDescription.Parameter parameter(LogicalTypeId type, int index) {
    return new ExpressionDescription.Parameter(
        io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.of(type),
        index,
        TestRegions.source("$p" + index));
  }

  /** {@link #benchmarkLike} with parameters 0 ({@code INT64}) and 1 ({@code STRING}). */
  private static ExpressionStageRegion parameterized(LogicalTypeId secondType) {
    return region(
        filter(
            1,
            call(
                "AND",
                call(
                    "GREATER_THAN",
                    ref(LogicalTypeId.INT64, 0, 0),
                    parameter(LogicalTypeId.INT64, 0)),
                call("IS_NOT_NULL", parameter(secondType, 1))),
            0));
  }

  @Test
  void parametersAreSlotsFilledPerExecutionNamedNeitherByIndexNorByValue() {
    StageIR ir = StageIRBuilder.build(parameterized(LogicalTypeId.STRING));
    List<StageIR.Node> parameters =
        ir.nodes().stream().filter(node -> node.op() == StageIR.Op.PARAMETER).toList();
    assertEquals(2, parameters.size(), ir.canonical());
    StageIR.Slot first = ir.slots().get(parameters.get(0).slot());
    assertEquals(StageIR.SlotType.LONG, first.type());
    assertEquals(0, first.parameter());
    assertEquals(null, first.value());
    assertEquals(StageIR.SlotType.UTF8, ir.slots().get(parameters.get(1).slot()).type());
    assertTrue(
        ir.canonical().contains("PARAMETER s" + parameters.get(0).slot() + " "), ir.canonical());
    assertFalse(ir.canonical().contains(" p0"), ir.canonical());
    assertEquals(StageIR.ValiditySource.CONSTANT, parameters.get(0).validitySource());
    // A literal of the same value and a parameter of another type are other regions.
    StageIR literal =
        StageIRBuilder.build(
            region(
                filter(
                    1,
                    call(
                        "AND",
                        call(
                            "GREATER_THAN",
                            ref(LogicalTypeId.INT64, 0, 0),
                            literal(LogicalTypeId.INT64, 3L)),
                        call("IS_NOT_NULL", string("x"))),
                    0)));
    assertNotEquals(ir.canonical(), literal.canonical());
    assertNotEquals(
        ir.canonical(), StageIRBuilder.build(parameterized(LogicalTypeId.INT64)).canonical());
    assertEquals(
        ir.canonical(), StageIRBuilder.build(parameterized(LogicalTypeId.STRING)).canonical());
  }

  @Test
  void theSameFilterOverAnotherParameterIndexHasTheSameCanonicalForm() {
    StageIR first =
        StageIRBuilder.build(
            region(
                filter(
                    1,
                    call(
                        "GREATER_THAN",
                        ref(LogicalTypeId.INT64, 0, 0),
                        parameter(LogicalTypeId.INT64, 0)),
                    0)));
    StageIR fourth =
        StageIRBuilder.build(
            region(
                filter(
                    1,
                    call(
                        "GREATER_THAN",
                        ref(LogicalTypeId.INT64, 0, 0),
                        parameter(LogicalTypeId.INT64, 3)),
                    0)));
    assertEquals(first.canonical(), fourth.canonical());
    assertEquals(0, first.slots().get(0).parameter());
    assertEquals(3, fourth.slots().get(0).parameter());
  }

  @Test
  void anUntypedNullParameterIsUnsupported() {
    StageIR ir =
        StageIRBuilder.build(
            region(filter(1, call("IS_NOT_NULL", parameter(LogicalTypeId.ANY, 0)), -1)));
    assertTrue(
        ir.nodes().stream().noneMatch(node -> node.op() == StageIR.Op.PARAMETER), ir.canonical());
    assertTrue(
        ir.nodes().stream().anyMatch(node -> node.op() == StageIR.Op.UNSUPPORTED), ir.canonical());
  }

  @Test
  void aParameterSlotHoldsNoValue() {
    assertThrows(
        IllegalArgumentException.class, () -> new StageIR.Slot(StageIR.SlotType.LONG, 1L, 0));
  }

  private static ExpressionStageRegion benchmarkLike(long value, String text) {
    return region(
        filter(
            1,
            call(
                "AND",
                call(
                    "GREATER_THAN",
                    ref(LogicalTypeId.INT64, 0, 0),
                    literal(LogicalTypeId.INT64, value)),
                call("EQUALS", ref(LogicalTypeId.STRING, 0, 1), string(text))),
            0),
        projection(
            2,
            computed(
                call("CONTAINS", ref(LogicalTypeId.STRING, 0, 1), string(text)), 0, 2, false)));
  }

  @Test
  void commonSubexpressionsMergeWithinAStepButNeverAcrossFilters() {
    var greater =
        call("GREATER_THAN", ref(LogicalTypeId.INT64, 0, 0), ref(LogicalTypeId.INT64, 0, 1));
    StageIR ir =
        StageIRBuilder.build(
            region(filter(1, call("AND", greater, greater), 0), filter(2, greater, 0)));
    List<StageIR.Node> comparisons =
        ir.nodes().stream()
            .filter(
                node ->
                    node.op() == StageIR.Op.CALL
                        && node.kernel().implementation() == ScalarImplementation.GREATER_THAN)
            .toList();
    assertEquals(2, comparisons.size(), ir.canonical());
    assertEquals(0, comparisons.get(0).step());
    assertEquals(1, comparisons.get(1).step());
    StageIR.Node and = ir.nodes().get(3);
    assertEquals(List.of(2, 2), and.inputs(), "both AND inputs are the one step-0 comparison");
  }

  @Test
  void lastUsesAndEventsFollowScalarPostOrder() {
    StageIR ir = StageIRBuilder.build(benchmarkLike(5L, "x"));
    List<StageIR.Event> events = ir.events();
    assertTrue(events.get(events.size() - 1).action() instanceof StageIR.WriteColumn);
    for (StageIR.Node node : ir.nodes()) {
      for (int input : node.inputs()) {
        assertTrue(input < node.id());
      }
    }
    StageIR.Node greater = ir.nodes().get(2);
    StageIR.Node and = ir.nodes().get(6);
    assertEquals(List.of(greater.id(), 5), and.inputs());
    assertTrue(greater.lastUse() >= 0);
  }

  @Test
  void aFallibleConversionKeepsItsSourceInASlot() {
    StageIR ir =
        StageIRBuilder.build(
            region(
                filter(
                    1,
                    call(
                        "GREATER_THAN",
                        ref(LogicalTypeId.DATE, 0, 0),
                        call("DATE", ref(LogicalTypeId.STRING, 0, 1))),
                    0)));
    StageIR.Node date =
        ir.nodes().stream().filter(StageIR.Node::fallible).findFirst().orElseThrow();
    assertEquals(StageIR.SlotType.SOURCE_REF, ir.slots().get(date.slot()).type());
    assertTrue(ir.canonical().contains("source=s" + date.slot()));
  }
}
