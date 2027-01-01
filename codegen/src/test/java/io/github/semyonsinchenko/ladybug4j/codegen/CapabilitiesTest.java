package io.github.semyonsinchenko.ladybug4j.codegen;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.KernelMethod;
import io.github.semyonsinchenko.ladybug4j.function.model.ErrorBehavior;
import io.github.semyonsinchenko.ladybug4j.function.model.NullRule;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.model.SideEffect;
import io.github.semyonsinchenko.ladybug4j.function.model.VectorCapability;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Classification is a deterministic function of the descriptor's fusion facts and flatness. */
class CapabilitiesTest {

  /** One call node over plain (or, with {@code flat}, flat) columns of the descriptor's types. */
  private static StageIR callOver(KernelDescriptor kernel, boolean flat, boolean literalSecond) {
    List<StageIR.Column> columns = new ArrayList<>();
    List<StageIR.Node> nodes = new ArrayList<>();
    List<StageIR.Slot> slots = new ArrayList<>();
    List<Integer> inputs = new ArrayList<>();
    for (int i = 0; i < kernel.inputTypes().size(); i++) {
      PhysicalTypeId type =
          kernel.inputTypes().get(i) == PhysicalTypeId.ANY
              ? PhysicalTypeId.INT64
              : kernel.inputTypes().get(i);
      int id = nodes.size();
      if (literalSecond && i == 1) {
        slots.add(new StageIR.Slot(StageIR.valueSlotType(type), null));
        nodes.add(
            leaf(
                id,
                StageIR.Op.LITERAL,
                slots.size() - 1,
                -1,
                inputType(kernel, type),
                type,
                StageIR.FLAT));
      } else {
        int domain = flat ? StageIR.FLAT : 0;
        columns.add(
            new StageIR.Column(
                new DataPos(0, i),
                inputType(kernel, type),
                type,
                true,
                flat ? StageIR.Encoding.FLAT : StageIR.Encoding.PLAIN,
                domain));
        nodes.add(
            leaf(
                id,
                StageIR.Op.COLUMN,
                -1,
                columns.size() - 1,
                inputType(kernel, type),
                type,
                domain));
      }
      inputs.add(id);
    }
    boolean allFlat = flat || inputs.stream().allMatch(i -> nodes.get(i).domain() == StageIR.FLAT);
    if (kernel.errorBehavior() != ErrorBehavior.NEVER) {
      slots.add(new StageIR.Slot(StageIR.SlotType.SOURCE_REF, TestRegions.source("f")));
    }
    nodes.add(
        new StageIR.Node(
            nodes.size(),
            StageIR.Op.CALL,
            inputs,
            kernel,
            kernel.errorBehavior() != ErrorBehavior.NEVER ? slots.size() - 1 : -1,
            -1,
            outputType(kernel),
            kernel.outputType(),
            kernel.nullRule() != NullRule.NEVER_NULL_INPUT_SENSITIVE,
            allFlat ? StageIR.Encoding.FLAT : StageIR.Encoding.PLAIN,
            allFlat ? StageIR.FLAT : 0,
            kernel.errorBehavior(),
            kernel.sideEffect(),
            TestRegions.source("f"),
            0,
            -1));
    return new StageIR(
        new ExpressionStageRegion(List.of(), List.of(), List.of(), List.of(), Set.of()),
        columns,
        nodes,
        List.of(),
        List.of(),
        slots);
  }

  /**
   * The logical type of an input of {@code kernel}: a decimal of the input's physical width when
   * the kernel reads decimals, whose constants come from the logical types, else {@code ANY}. The
   * inputs of a downscale and of decimal {@code FLOOR} and {@code CEIL} have scale 1, every other
   * decimal scale 0.
   */
  private static LogicalType inputType(KernelDescriptor kernel, PhysicalTypeId physical) {
    return switch (kernel.implementation()) {
      case DECIMAL_ADD,
          DECIMAL_SUBTRACT,
          DECIMAL_MULTIPLY,
          DECIMAL_MULTIPLY_CAPPED,
          DECIMAL_DIVIDE,
          DECIMAL_MODULO,
          DECIMAL_UPSCALE,
          CAST_FROM_DECIMAL ->
          widestDecimal(physical, 0);
      case DECIMAL_DOWNSCALE, DECIMAL_FLOOR, DECIMAL_CEIL -> widestDecimal(physical, 1);
      default -> LogicalType.of(LogicalTypeId.ANY);
    };
  }

  /** The logical result type of {@code kernel}: a decimal when it returns one, else {@code ANY}. */
  private static LogicalType outputType(KernelDescriptor kernel) {
    return switch (kernel.implementation()) {
      case DECIMAL_ADD,
          DECIMAL_SUBTRACT,
          DECIMAL_MULTIPLY,
          DECIMAL_MULTIPLY_CAPPED,
          DECIMAL_DIVIDE,
          DECIMAL_MODULO,
          DECIMAL_DOWNSCALE,
          CAST_TO_DECIMAL,
          DECIMAL_FLOOR,
          DECIMAL_CEIL ->
          widestDecimal(kernel.outputType(), 0);
      case DECIMAL_UPSCALE -> widestDecimal(kernel.outputType(), 1);
      default -> LogicalType.of(LogicalTypeId.ANY);
    };
  }

  private static LogicalType widestDecimal(PhysicalTypeId physical, int scale) {
    return LogicalType.decimal(
        switch (physical.width()) {
          case 2 -> 4;
          case 4 -> 9;
          case 8 -> 18;
          default -> 38;
        },
        scale);
  }

  private static StageIR.Node leaf(
      int id,
      StageIR.Op op,
      int slot,
      int column,
      LogicalType logical,
      PhysicalTypeId type,
      int domain) {
    return new StageIR.Node(
        id,
        op,
        List.of(),
        null,
        slot,
        column,
        logical,
        type,
        true,
        domain == StageIR.FLAT ? StageIR.Encoding.FLAT : StageIR.Encoding.PLAIN,
        domain,
        ErrorBehavior.NEVER,
        SideEffect.NONE,
        TestRegions.source("x"),
        0,
        -1);
  }

  private static KernelDescriptor descriptor(
      ScalarImplementation implementation,
      List<PhysicalTypeId> inputs,
      KernelMethod definition,
      String reason,
      SideEffect sideEffect) {
    return new KernelDescriptor(
        implementation,
        definition,
        inputs,
        PhysicalTypeId.BOOL,
        NullRule.PROPAGATE,
        ErrorBehavior.NEVER,
        sideEffect,
        VectorCapability.PRIMITIVE_LANES,
        1,
        1,
        1,
        reason,
        "synthetic",
        List.of());
  }

  @Test
  void everyFusableKernelIsAScalarLaneUnflatAndAScalarBatchFlat() {
    int checked = 0;
    for (KernelDescriptor kernel : KernelDescriptors.all()) {
      // List kernels name a fusion boundary; they run through their generated interpreter kernel.
      if (kernel.definition().isNone() || !kernel.unfusableReason().isEmpty()) {
        continue;
      }
      StageIR unflat = callOver(kernel, false, false);
      StageIR.Node node = unflat.nodes().getLast();
      Capabilities.Classification lane = Capabilities.classify(unflat, node);
      assertEquals(NodeClass.SCALAR_LANE, lane.nodeClass(), kernel.toString());
      assertEquals(lane, Capabilities.classify(unflat, node), "deterministic");
      StageIR flat = callOver(kernel, true, false);
      assertEquals(
          NodeClass.SCALAR_BATCH,
          Capabilities.classify(flat, flat.nodes().getLast()).nodeClass(),
          kernel.toString());
      checked++;
    }
    // The comparison, arithmetic and cast kernels of every integer width; the 61 floating
    // comparison, arithmetic and cast kernels (^ is a scalar-only kernel); the 227 INT128, UINT128
    // and decimal kernels; the 26 temporal casts; the 18 exact comparisons between mismatched
    // exact types; the six capped decimal products; the four decimal remainders; the 19 fusable
    // interval comparisons and
    // operators; the 30 fixed-width temporal kernels; STARTS_WITH and ENDS_WITH; the 57 numeric
    // function kernels (PI() has no operand and is folded); OFFSET; the 17 casts from STRING to the
    // integer, floating, BOOL and decimal types; the six 128-bit ABS, FLOOR and CEIL kernels, the
    // eight decimal FLOOR and CEIL kernels, GAMMA and LGAMMA.
    assertEquals(676, checked);
  }

  @Test
  void classificationTakesNoMachineInputAndKeepsTheFixedWidthClass() {
    // There is no species parameter: the same IR gives the same class on every JVM.
    KernelDescriptor lessThan =
        KernelDescriptors.lookup(
                ScalarImplementation.LESS_THAN, List.of(PhysicalTypeId.INT64, PhysicalTypeId.INT64))
            .orElseThrow();
    StageIR ir = callOver(lessThan, false, false);
    assertEquals(
        NodeClass.SCALAR_LANE, Capabilities.classify(ir, ir.nodes().getLast()).nodeClass());
  }

  @Test
  void aStringEqualityAgainstAConstantIsAScalarLane() {
    KernelDescriptor equals =
        KernelDescriptors.lookup(
                ScalarImplementation.EQUALS, List.of(PhysicalTypeId.STRING, PhysicalTypeId.STRING))
            .orElseThrow();
    StageIR ir = callOver(equals, false, true);
    assertEquals(
        NodeClass.SCALAR_LANE, Capabilities.classify(ir, ir.nodes().getLast()).nodeClass());
  }

  @Test
  void aSideEffectForcesFallback() {
    KernelDescriptor mutating =
        descriptor(
            ScalarImplementation.EQUALS,
            List.of(PhysicalTypeId.INT64, PhysicalTypeId.INT64),
            new KernelMethod("ComparisonDefinitions", "equalsInt64"),
            "",
            SideEffect.MUTATES_STATE);
    StageIR ir = callOver(mutating, false, false);
    assertEquals(
        NodeClass.SIDE_EFFECT, Capabilities.classify(ir, ir.nodes().getLast()).nodeClass());
  }

  @Test
  void aStatedReasonAndAMissingDefinitionAreUnsupportedWithTheReason() {
    KernelDescriptor unfusable =
        descriptor(
            ScalarImplementation.EQUALS,
            List.of(PhysicalTypeId.INT64, PhysicalTypeId.INT64),
            new KernelMethod("ComparisonDefinitions", "equalsInt64"),
            "measured too slow on this shape",
            SideEffect.NONE);
    StageIR unfusableIr = callOver(unfusable, false, false);
    Capabilities.Classification reason =
        Capabilities.classify(unfusableIr, unfusableIr.nodes().getLast());
    assertEquals(NodeClass.UNSUPPORTED, reason.nodeClass());
    assertEquals("measured too slow on this shape", reason.reason());

    KernelDescriptor missing =
        descriptor(
            ScalarImplementation.COUNT,
            List.of(PhysicalTypeId.INT64),
            KernelMethod.NONE,
            "",
            SideEffect.NONE);
    StageIR missingIr = callOver(missing, false, false);
    Capabilities.Classification noDefinition =
        Capabilities.classify(missingIr, missingIr.nodes().getLast());
    assertEquals(NodeClass.UNSUPPORTED, noDefinition.nodeClass());
    assertEquals("no kernel definition", noDefinition.reason());
  }
}
