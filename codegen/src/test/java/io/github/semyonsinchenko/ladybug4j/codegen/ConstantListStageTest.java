package io.github.semyonsinchenko.ladybug4j.codegen;

import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.computed;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.literal;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.projection;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.ref;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.region;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.string;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.function.ConstantListMembership;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.RegionHarness;
import io.github.semyonsinchenko.ladybug4j.processor.StageBindings;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The kernel-emitter scenario "A constant list membership fuses as comparisons": {@code x IN [c1,
 * ..., cn]} over at most {@link ConstantListMembership#FUSED_LIST_ELEMENTS} non-null constants of
 * {@code x}'s type lowers to {@code x = c1 OR ... OR x = cn} and agrees with the scalar list
 * kernel; a longer list or a null element keeps the list kernel's boundary.
 */
class ConstantListStageTest {

  /** {@code LIST_CONTAINS(LIST_CREATION(constants), value)} with the mapper's kernels. */
  private static ExpressionDescription contains(
      LogicalTypeId element, ExpressionDescription value, List<ExpressionDescription> constants) {
    LogicalType listType = LogicalType.list(LogicalType.of(element));
    ExpressionDescription list =
        new ExpressionDescription.Function(
            TestRegions.REGISTRY.lookup("LIST_CREATION").orElseThrow().overloads().getFirst(),
            KernelDescriptors.lookup(
                    ScalarImplementation.LIST_CREATION, List.of(PhysicalTypeId.ANY))
                .orElseThrow(),
            constants,
            listType,
            TestRegions.source("list"));
    return new ExpressionDescription.Function(
        TestRegions.REGISTRY
            .lookup("LIST_CONTAINS")
            .orElseThrow()
            .matchScalar(List.of(LogicalTypeId.LIST, element)),
        KernelDescriptors.lookup(
                ScalarImplementation.LIST_CONTAINS,
                List.of(PhysicalTypeId.LIST, element.physicalType()))
            .orElseThrow(),
        List.of(list, value),
        LogicalType.BOOL,
        TestRegions.source("in"));
  }

  private static List<ExpressionDescription> integers(int count) {
    List<ExpressionDescription> constants = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      constants.add(literal(LogicalTypeId.INT64, (long) (3 * i)));
    }
    return constants;
  }

  private static ExpressionStageRegion projecting(ExpressionDescription membership) {
    return region(projection(1, computed(membership, 0, 1, false)));
  }

  private static long count(StageIR ir, StageIR.Op op, ScalarImplementation implementation) {
    return ir.nodes().stream()
        .filter(
            node ->
                node.op() == op
                    && (implementation == null || node.kernel().implementation() == implementation))
        .count();
  }

  @Test
  void aConstantListLowersToOneComparisonPerElement() {
    int elements = ConstantListMembership.FUSED_LIST_ELEMENTS;
    StageIR ir =
        StageIRBuilder.build(
            projecting(
                contains(LogicalTypeId.INT64, ref(LogicalTypeId.INT64, 0, 0), integers(elements))));
    assertEquals(0, count(ir, StageIR.Op.UNSUPPORTED, null), ir.canonical());
    assertEquals(elements, count(ir, StageIR.Op.CALL, ScalarImplementation.EQUALS));
    assertEquals(elements - 1, count(ir, StageIR.Op.CALL, ScalarImplementation.OR));
  }

  @Test
  void longListsAndNullElementsKeepTheListKernelBoundary() {
    List<ExpressionDescription> withNull = new ArrayList<>(integers(3));
    withNull.add(literal(LogicalTypeId.INT64, null));
    for (ExpressionDescription membership :
        List.of(
            contains(
                LogicalTypeId.INT64,
                ref(LogicalTypeId.INT64, 0, 0),
                integers(ConstantListMembership.FUSED_LIST_ELEMENTS + 1)),
            contains(LogicalTypeId.INT64, ref(LogicalTypeId.INT64, 0, 0), withNull))) {
      StageIR ir = StageIRBuilder.build(projecting(membership));
      StageIR.Node root = ir.nodes().getLast();
      assertEquals(StageIR.Op.UNSUPPORTED, root.op(), ir.canonical());
      assertEquals(ScalarImplementation.LIST_CONTAINS, root.kernel().implementation());
    }
  }

  /** Generated memberships equal the scalar list kernel's, nulls included, in every selection. */
  @Test
  void generatedMembershipsMatchTheListKernel() {
    int rows = 150;
    Object[] integers = new Object[rows];
    Object[] strings = new Object[rows];
    for (int i = 0; i < rows; i++) {
      integers[i] = i % 7 == 0 ? null : (long) (i % 40);
      strings[i] = i % 5 == 0 ? null : TestStages.STRINGS[i % TestStages.STRINGS.length];
    }
    List<ExpressionDescription> words = new ArrayList<>();
    for (int i = 0; i < 9; i += 2) {
      words.add(string(TestStages.STRINGS[i]));
    }
    record Case(LogicalTypeId type, Object[] values, ExpressionDescription membership) {}
    List<Case> cases =
        List.of(
            new Case(
                LogicalTypeId.INT64,
                integers,
                contains(LogicalTypeId.INT64, ref(LogicalTypeId.INT64, 0, 0), integers(12))),
            new Case(
                LogicalTypeId.STRING,
                strings,
                contains(LogicalTypeId.STRING, ref(LogicalTypeId.STRING, 0, 0), words)));
    for (Case scenario : cases) {
      ExpressionStageRegion region = projecting(scenario.membership());
      List<RegionHarness.ChunkSpec> chunks =
          List.of(
              new RegionHarness.ChunkSpec(
                  false, List.of(scenario.type(), LogicalTypeId.BOOL), List.of(1), false));
      for (SelectionForm form : SelectionForm.values()) {
        int[] positions = new int[rows - 9];
        for (int i = 0; i < positions.length; i++) {
          positions[i] = i + 4;
        }
        RegionHarness.Spec spec =
            new RegionHarness.Spec(
                region,
                chunks,
                List.of(
                    new RegionHarness.Batch(
                        List.of(
                            new RegionHarness.ChunkBatch(
                                rows,
                                0,
                                form,
                                positions,
                                0,
                                new Object[][] {scenario.values(), new Object[rows]})))),
                List.of(new DataPos(0, 1)));
        RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, 1);
        RegionHarness.Run generated =
            RegionHarness.run(spec, TestStages.bind(TestStages.compile(region)), 1);
        String what = scenario.type() + " " + form;
        assertNull(scalar.failure(), what);
        assertNull(generated.failure(), what);
        assertEquals(scalar.snapshots(), generated.snapshots(), what);
        assertTrue(generated.profile().get(QueryProfile.Metric.GENERATED_BATCHES, 1) > 0, what);
      }
    }
  }
}
