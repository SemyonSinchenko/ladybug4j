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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import io.github.semyonsinchenko.ladybug4j.processor.RegionHarness;
import io.github.semyonsinchenko.ladybug4j.processor.StageBindings;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Every template renders trusted source and compiles with Janino under every species policy (design
 * D6). Policies other than the machine's are compiled but not executed here.
 */
class CodegenTemplatesTest {

  static final String HOSTILE = "\"); System.exit(1); //";

  private static final String[] COMPARISONS = {
    "EQUALS", "NOT_EQUALS", "LESS_THAN", "LESS_THAN_EQUALS", "GREATER_THAN", "GREATER_THAN_EQUALS"
  };

  /** Chunk 0 slots: INT64, STRING, DATE, BOOL, ID; chunk 1 (flat) slots: the same types. */
  private static ExpressionDescription column(LogicalTypeId type, int chunk) {
    int slot =
        switch (type) {
          case INT64 -> 0;
          case STRING -> 1;
          case DATE -> 2;
          case BOOL -> 3;
          default -> 4;
        };
    return ref(type, chunk, slot);
  }

  private static ExpressionDescription constant(LogicalTypeId type) {
    return switch (type) {
      case INT64 -> literal(type, 1234567L);
      case STRING -> string(HOSTILE);
      case DATE -> literal(type, 7654);
      case BOOL -> literal(type, true);
      default -> column(type, 1);
    };
  }

  /** One region per template shape: every comparison, type, and operand flatness, and more. */
  static List<ExpressionStageRegion> templateRegions() {
    List<ExpressionStageRegion> regions = new ArrayList<>();
    List<LogicalTypeId> types =
        List.of(
            LogicalTypeId.INT64,
            LogicalTypeId.STRING,
            LogicalTypeId.DATE,
            LogicalTypeId.BOOL,
            LogicalTypeId.INTERNAL_ID);
    for (String comparison : COMPARISONS) {
      for (LogicalTypeId type : types) {
        ExpressionDescription plain = column(type, 0);
        regions.add(region(Set.of(1), filter(1, call(comparison, plain, constant(type)), 0)));
        regions.add(region(Set.of(1), filter(1, call(comparison, constant(type), plain), 0)));
        regions.add(region(Set.of(1), filter(1, call(comparison, plain, column(type, 1)), 0)));
        regions.add(
            region(Set.of(1), filter(1, call(comparison, column(type, 1), constant(type)), -1)));
      }
    }
    var dateOfText = call("DATE", ref(LogicalTypeId.STRING, 0, 1));
    regions.add(
        region(
            Set.of(1),
            filter(
                1,
                call(
                    "AND",
                    call("CONTAINS", ref(LogicalTypeId.STRING, 0, 1), string(HOSTILE)),
                    call("IS_NOT_NULL", ref(LogicalTypeId.INTERNAL_ID, 0, 4))),
                0),
            projection(
                2,
                computed(dateOfText, 0, 5, false),
                computed(call("DATE", string("2010-01-01")), 2, 0, true),
                computed(
                    call("AND", ref(LogicalTypeId.BOOL, 1, 3), literal(LogicalTypeId.BOOL, false)),
                    3,
                    0,
                    true)),
            filter(
                3,
                call("GREATER_THAN", ref(LogicalTypeId.DATE, 0, 5), ref(LogicalTypeId.DATE, 0, 2)),
                0),
            filter(4, ref(LogicalTypeId.BOOL, 0, 3), 0),
            filter(5, call("IS_NOT_NULL", ref(LogicalTypeId.STRING, 1, 1)), -1)));
    return regions;
  }

  private static List<String> forbiddenText(ExpressionStageRegion region) {
    List<String> texts = new ArrayList<>(List.of(HOSTILE, "System.exit", "1234567", "7654"));
    texts.add("2010-01-01");
    for (ExpressionStageRegion.Step step : region.steps()) {
      if (step instanceof ExpressionStageRegion.FilterStep filter) {
        texts.add(filter.predicate().source().renderedText());
      }
    }
    texts.add("c0.");
    return texts;
  }

  @Test
  void everyTemplateRendersTrustedSourceAndCompilesUnderEveryPolicy() {
    int compiled = 0;
    for (ExpressionStageRegion region : templateRegions()) {
      StageIR ir = StageIRBuilder.build(region);
      for (int bits : new int[] {0, 128, 256, 512}) {
        SpeciesPolicy policy = SpeciesPolicy.of(bits);
        var classes = Capabilities.classify(ir, policy);
        Partition partition = Partition.of(ir, classes, CodegenOptions.MAX_NODES_PER_RUN);
        assertNull(partition.ineligible(), ir.canonical());
        String name = "Stage_template" + compiled;
        String source = CodegenTemplates.render(ir, partition, classes, policy, name);
        for (String forbidden : forbiddenText(region)) {
          assertFalse(source.contains(forbidden), forbidden + " leaked into\n" + source);
        }
        StageCompiler.Outcome outcome = StageCompiler.compile(source, name, 1_000_000, 0);
        assertNotNull(outcome.factory(), () -> outcome.detail() + "\n" + source);
        compiled++;
      }
    }
    assertEquals(4 * (6 * 5 * 4 + 1), compiled);
  }

  @Test
  void aHostileLiteralStaysInItsSlotAndTheStageReturnsTheScalarResult() {
    ExpressionStageRegion region =
        region(filter(1, call("EQUALS", ref(LogicalTypeId.STRING, 0, 1), string(HOSTILE)), 0));
    RegionCompilation compiled = TestStages.compile(region, SpeciesPolicy.current());
    StageIR ir = compiled.ir;
    String source =
        CodegenTemplates.render(
            ir, compiled.partition, compiled.classes, SpeciesPolicy.current(), "Stage_hostile");
    assertFalse(source.contains(HOSTILE));
    assertFalse(source.contains("System.exit"));
    assertEquals(
        HOSTILE,
        new String(
            ((io.github.semyonsinchenko.ladybug4j.function.string.Utf8Constant)
                    ir.slots().getFirst().value())
                .copyBytes(),
            java.nio.charset.StandardCharsets.UTF_8));
    Random random = new Random(3);
    List<RegionHarness.Batch> batches = new ArrayList<>();
    for (int i = 0; i < 6; i++) {
      RegionHarness.Batch batch =
          TestStages.batch(
              random,
              GeneratedRegionStateTest.CHUNKS,
              500,
              0,
              SelectionForm.values()[i % 3],
              50,
              10);
      Object[] names = batch.chunks().getFirst().values()[1];
      for (int row = 0; row < names.length; row += 7) {
        names[row] = HOSTILE;
      }
      batches.add(batch);
    }
    RegionHarness.Spec spec =
        new RegionHarness.Spec(region, GeneratedRegionStateTest.CHUNKS, batches, List.of());
    RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, 1);
    RegionHarness.Run generated = RegionHarness.run(spec, TestStages.bind(compiled), 1);
    assertEquals(scalar.snapshots(), generated.snapshots());
    assertFalse(generated.snapshots().isEmpty());
  }

  @Test
  void literalValuesShareOneGeneratedClass() {
    CodegenOptions options = CodegenOptions.defaults();
    SpeciesPolicy policy = SpeciesPolicy.of(256);
    StageCacheKey five =
        StageCacheKey.of(
            StageIRBuilder.build(
                region(
                    filter(
                        1,
                        call(
                            "GREATER_THAN",
                            ref(LogicalTypeId.INT64, 0, 0),
                            literal(LogicalTypeId.INT64, 5L)),
                        0))),
            policy,
            options);
    StageCacheKey nine =
        StageCacheKey.of(
            StageIRBuilder.build(
                region(
                    filter(
                        7,
                        call(
                            "GREATER_THAN",
                            ref(LogicalTypeId.INT64, 2, 3),
                            literal(LogicalTypeId.INT64, 9L)),
                        2))),
            policy,
            options);
    assertEquals(five, nine);
    assertEquals(five.className(), nine.className());
    // Through one cache, the second region hits and shares the first one's class.
    StageCache cache = new StageCache(4);
    RegionCompilation first = literalFilter(5L);
    RegionCompilation second = literalFilter(9L);
    for (RegionCompilation compilation : List.of(first, second)) {
      compilation.compile(
          cache,
          options,
          SpeciesPolicy.current(),
          new io.github.semyonsinchenko.ladybug4j.function.string.StringKernelPolicy(),
          io.github.semyonsinchenko.ladybug4j.function.string.StringKernelPolicy
              .currentMachineFacts());
    }
    assertEquals(StageCache.Status.MISS, first.cacheStatus);
    assertEquals(StageCache.Status.HIT, second.cacheStatus);
    assertSame(first.factory.type(), second.factory.type());
    assertEquals(List.of(5L), constants(first));
    assertEquals(List.of(9L), constants(second));
  }

  private static RegionCompilation literalFilter(long value) {
    return RegionCompilation.analyze(
        null,
        region(
            filter(
                1,
                call(
                    "GREATER_THAN",
                    ref(LogicalTypeId.INT64, 0, 0),
                    literal(LogicalTypeId.INT64, value)),
                0)),
        SpeciesPolicy.current());
  }

  private static List<Object> constants(RegionCompilation compilation) {
    List<Object> values = new java.util.ArrayList<>();
    for (StageIR.Slot slot : compilation.ir.slots()) {
      values.add(slot.value());
    }
    return values;
  }

  /** Data positions never reach the source: frame indices do. */
  @Test
  void dataPositionsAreFrameIndices() {
    StageIR ir =
        StageIRBuilder.build(
            region(
                filter(
                    4,
                    call(
                        "GREATER_THAN",
                        ref(LogicalTypeId.INT64, 3, 9),
                        literal(LogicalTypeId.INT64, 5L)),
                    3)));
    assertEquals(new DataPos(3, 9), ir.columns().getFirst().position());
    var classes = Capabilities.classify(ir, SpeciesPolicy.of(256));
    String source =
        CodegenTemplates.render(
            ir, Partition.of(ir, classes, 64), classes, SpeciesPolicy.of(256), "Stage_positions");
    assertFalse(source.contains("[9]") || source.contains("[3]"), source);
  }
}
