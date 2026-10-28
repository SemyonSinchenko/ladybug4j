package io.github.semyonsinchenko.ladybug4j.codegen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.function.ErrorBehavior;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.NullRule;
import io.github.semyonsinchenko.ladybug4j.function.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.SideEffect;
import io.github.semyonsinchenko.ladybug4j.function.VectorCapability;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Table-driven classification over every implemented scalar kernel and species policy (D3). */
class CapabilitiesTest {

  private static final List<SpeciesPolicy> POLICIES =
      List.of(
          SpeciesPolicy.of(128), SpeciesPolicy.of(256), SpeciesPolicy.of(512), SpeciesPolicy.of(0));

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
        nodes.add(leaf(id, StageIR.Op.LITERAL, slots.size() - 1, -1, type, StageIR.FLAT));
      } else {
        int domain = flat ? StageIR.FLAT : 0;
        columns.add(
            new StageIR.Column(
                new DataPos(0, i),
                LogicalTypeId.ANY,
                type,
                true,
                flat ? StageIR.Encoding.FLAT : StageIR.Encoding.PLAIN,
                domain));
        nodes.add(leaf(id, StageIR.Op.COLUMN, -1, columns.size() - 1, type, domain));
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
            LogicalTypeId.ANY,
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

  private static StageIR.Node leaf(
      int id, StageIR.Op op, int slot, int column, PhysicalTypeId type, int domain) {
    return new StageIR.Node(
        id,
        op,
        List.of(),
        null,
        slot,
        column,
        LogicalTypeId.ANY,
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

  /** The table of design D3, as expected for an unflat call under {@code policy}. */
  private static NodeClass expected(KernelDescriptor kernel, SpeciesPolicy policy) {
    PhysicalTypeId type = kernel.inputTypes().isEmpty() ? null : kernel.inputTypes().getFirst();
    return switch (kernel.implementation()) {
      case EQUALS, NOT_EQUALS, LESS_THAN, LESS_THAN_EQUALS, GREATER_THAN, GREATER_THAN_EQUALS ->
          switch (type) {
            case INT64, INT32, INTERNAL_ID ->
                policy.vectorBits() == 0 ? NodeClass.SCALAR_LANE : NodeClass.VECTOR_MASKED;
            case BOOL -> NodeClass.VECTOR_MASKED;
            case STRING -> NodeClass.SCALAR_LANE;
            default -> NodeClass.UNSUPPORTED;
          };
      case AND, IS_NOT_NULL -> NodeClass.VECTOR_DENSE;
      case CONTAINS, TO_DATE -> NodeClass.SCALAR_LANE;
      case AGGREGATE, UNIMPLEMENTED -> NodeClass.UNSUPPORTED;
    };
  }

  @Test
  void everyImplementedKernelClassifiesAsTheDesignTableUnderEveryPolicy() {
    int checked = 0;
    for (KernelDescriptor kernel : KernelDescriptors.all()) {
      if (kernel.implementation() == ScalarImplementation.AGGREGATE) {
        continue;
      }
      for (SpeciesPolicy policy : POLICIES) {
        StageIR ir = callOver(kernel, false, false);
        StageIR.Node node = ir.nodes().getLast();
        Capabilities.Classification classification = Capabilities.classify(ir, node, policy);
        assertEquals(
            expected(kernel, policy),
            classification.nodeClass(),
            kernel.implementation() + " " + kernel.inputTypes() + " under " + policy.render());
        assertEquals(classification, Capabilities.classify(ir, node, policy), "deterministic");
        if (policy.vectorBits() == 0
            && classification.nodeClass() == NodeClass.SCALAR_LANE
            && kernel.capability() == VectorCapability.PRIMITIVE_LANES) {
          assertTrue(
              classification.reason().contains("no vector support"), classification.reason());
        }
        checked++;
      }
    }
    assertEquals(4 * (6 * 5 + 4), checked);
  }

  @Test
  void aCallOverOnlyFlatInputsRunsOncePerBatch() {
    for (KernelDescriptor kernel : KernelDescriptors.all()) {
      if (kernel.implementation() == ScalarImplementation.AGGREGATE) {
        continue;
      }
      StageIR ir = callOver(kernel, true, false);
      assertEquals(
          NodeClass.SCALAR_BATCH,
          Capabilities.classify(ir, ir.nodes().getLast(), SpeciesPolicy.of(256)).nodeClass(),
          kernel.implementation() + " " + kernel.inputTypes());
    }
  }

  @Test
  void aStringEqualityAgainstAConstantUsesTheStringTemplate() {
    KernelDescriptor equals =
        KernelDescriptors.lookup(
                ScalarImplementation.EQUALS, List.of(PhysicalTypeId.STRING, PhysicalTypeId.STRING))
            .orElseThrow();
    StageIR ir = callOver(equals, false, true);
    Capabilities.Classification classification =
        Capabilities.classify(ir, ir.nodes().getLast(), SpeciesPolicy.of(256));
    assertEquals(NodeClass.SCALAR_LANE, classification.nodeClass());
    assertTrue(classification.reason().contains("length prefilter"), classification.reason());
  }

  @Test
  void aSideEffectAndAnUnknownEncodingAreNotGenerated() {
    KernelDescriptor mutating =
        new KernelDescriptor(
            ScalarImplementation.EQUALS,
            List.of(PhysicalTypeId.INT64, PhysicalTypeId.INT64),
            PhysicalTypeId.BOOL,
            NullRule.PROPAGATE,
            ErrorBehavior.NEVER,
            SideEffect.MUTATES_STATE,
            VectorCapability.PRIMITIVE_LANES,
            1,
            1,
            1,
            "synthetic");
    StageIR effect = callOver(mutating, false, false);
    assertEquals(
        NodeClass.SIDE_EFFECT,
        Capabilities.classify(effect, effect.nodes().getLast(), SpeciesPolicy.of(256)).nodeClass());
    KernelDescriptor doubles =
        new KernelDescriptor(
            ScalarImplementation.EQUALS,
            List.of(PhysicalTypeId.DOUBLE, PhysicalTypeId.DOUBLE),
            PhysicalTypeId.BOOL,
            NullRule.PROPAGATE,
            ErrorBehavior.NEVER,
            SideEffect.NONE,
            VectorCapability.PRIMITIVE_LANES,
            1,
            1,
            1,
            "synthetic");
    StageIR unknown = callOver(doubles, false, false);
    Capabilities.Classification classification =
        Capabilities.classify(unknown, unknown.nodes().getLast(), SpeciesPolicy.of(256));
    assertEquals(NodeClass.UNSUPPORTED, classification.nodeClass());
    assertTrue(classification.reason().contains("DOUBLE"), classification.reason());
  }
}
