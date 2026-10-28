package io.github.semyonsinchenko.ladybug4j.codegen;

import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.call;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.filter;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.literal;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.ref;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.region;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.string;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Blocks, islands, liveness, and fallible placement (design D4). */
class PartitionTest {

  private static Partition partition(ExpressionStageRegion region) {
    StageIR ir = StageIRBuilder.build(region);
    return Partition.of(ir, Capabilities.classify(ir, SpeciesPolicy.of(256)), 64);
  }

  private static List<Partition.Kind> kinds(Partition partition) {
    return partition.runs().stream().map(Partition.Run::kind).toList();
  }

  @Test
  void aStringOrderingBetweenFixedWidthComparisonsIsAnIslandBetweenBlocks() {
    // c.length > 1000 AND c.name < c.other AND c.date > c.date2, as the spec scenario.
    Partition partition =
        partition(
            region(
                filter(
                    1,
                    call(
                        "AND",
                        call(
                            "AND",
                            call(
                                "GREATER_THAN",
                                ref(LogicalTypeId.INT64, 0, 0),
                                literal(LogicalTypeId.INT64, 1000L)),
                            call(
                                "LESS_THAN",
                                ref(LogicalTypeId.STRING, 0, 1),
                                ref(LogicalTypeId.STRING, 0, 2))),
                        call(
                            "GREATER_THAN",
                            ref(LogicalTypeId.DATE, 0, 3),
                            ref(LogicalTypeId.DATE, 0, 4))),
                    0)));
    assertEquals(
        List.of(Partition.Kind.VECTOR, Partition.Kind.ISLAND, Partition.Kind.VECTOR),
        kinds(partition));
    StageIR ir = partition.ir();
    // The INT64 comparison and the string island outlive their runs; nothing else does.
    List<Integer> materialized = partition.scratch();
    assertEquals(2, materialized.size(), ir.canonical());
    for (int node : materialized) {
      assertTrue(
          ir.nodes().get(node).kernel().implementation()
                  == io.github.semyonsinchenko.ladybug4j.function.ScalarImplementation.GREATER_THAN
              || ir.nodes().get(node).kernel().implementation()
                  == io.github.semyonsinchenko.ladybug4j.function.ScalarImplementation.LESS_THAN);
    }
    assertEquals(Partition.Storage.REGISTER, partition.storage(ir.nodes().size() - 1));
  }

  @Test
  void aOneBlockRegionMaterializesNothing() {
    Partition partition =
        partition(
            region(
                filter(
                    1,
                    call(
                        "AND",
                        call(
                            "GREATER_THAN",
                            ref(LogicalTypeId.INT64, 0, 0),
                            literal(LogicalTypeId.INT64, 1000L)),
                        call("IS_NOT_NULL", ref(LogicalTypeId.STRING, 0, 1))),
                    0)));
    assertEquals(List.of(Partition.Kind.VECTOR), kinds(partition));
    assertTrue(partition.scratch().isEmpty());
  }

  @Test
  void aFallibleSecondFilterRunsAloneAfterTheFirstFilterRefined() {
    // c.length > 1000, then c.date > DATE(c.text): the conversion sees the refined mask.
    Partition partition =
        partition(
            region(
                filter(
                    1,
                    call(
                        "GREATER_THAN",
                        ref(LogicalTypeId.INT64, 0, 0),
                        literal(LogicalTypeId.INT64, 1000L)),
                    0),
                filter(
                    2,
                    call(
                        "GREATER_THAN",
                        ref(LogicalTypeId.DATE, 0, 1),
                        call("DATE", ref(LogicalTypeId.STRING, 0, 2))),
                    0)));
    List<Partition.Run> runs = partition.runs();
    assertEquals(
        List.of(Partition.Kind.VECTOR, Partition.Kind.ISLAND, Partition.Kind.VECTOR),
        kinds(partition));
    assertTrue(runs.get(0).refines(), "the first filter refines before the conversion");
    assertTrue(runs.get(1).fallible());
    assertEquals(1, runs.get(1).nodeCount());
    StageIR ir = partition.ir();
    int date = ir.nodes().stream().filter(StageIR.Node::fallible).findFirst().orElseThrow().id();
    assertEquals(List.of(date), partition.scratch());
  }

  @Test
  void aFlatConversionJoinsThePreludeOnlyBeforeAnyRefinement() {
    Partition partition =
        partition(
            region(
                filter(
                    1,
                    call(
                        "GREATER_THAN",
                        ref(LogicalTypeId.INT64, 0, 0),
                        literal(LogicalTypeId.INT64, 1000L)),
                    0),
                filter(
                    2,
                    call(
                        "GREATER_THAN",
                        ref(LogicalTypeId.DATE, 0, 1),
                        call("DATE", string("2010-01-01"))),
                    0)));
    List<Partition.Run> runs = partition.runs();
    assertEquals(2, runs.size());
    assertEquals(1, runs.get(1).prelude().size(), "the flat DATE runs once, after filter 1");
    assertTrue(runs.get(0).prelude().isEmpty());
  }

  @Test
  void eachRowDomainGetsItsOwnRuns() {
    Partition partition =
        partition(
            region(
                filter(
                    1,
                    call(
                        "GREATER_THAN",
                        ref(LogicalTypeId.INT64, 0, 0),
                        literal(LogicalTypeId.INT64, 1L)),
                    0),
                filter(
                    2,
                    call(
                        "GREATER_THAN",
                        ref(LogicalTypeId.INT64, 1, 0),
                        literal(LogicalTypeId.INT64, 1L)),
                    1)));
    List<Partition.Run> runs = partition.runs();
    assertEquals(2, runs.size());
    assertEquals(0, runs.get(0).domain());
    assertEquals(1, runs.get(1).domain());
    assertTrue(partition.scratch().isEmpty());
  }
}
