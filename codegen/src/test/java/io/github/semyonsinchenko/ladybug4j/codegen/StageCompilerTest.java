package io.github.semyonsinchenko.ladybug4j.codegen;

import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.call;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.filter;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.literal;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.ref;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.region;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ComparisonDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;
import io.github.semyonsinchenko.ladybug4j.function.scalar.ScalarFunctions;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/** Budgets, method splitting, the filtering class loader, and the field audit (design D7). */
class StageCompilerTest {

  private static ExpressionStageRegion simpleRegion() {
    return region(
        filter(
            1,
            call("GREATER_THAN", ref(LogicalTypeId.INT64, 0, 0), literal(LogicalTypeId.INT64, 5L)),
            0));
  }

  private static String render(ExpressionStageRegion region, String name) {
    StageIR ir = StageIRBuilder.build(region);
    return StageEmitter.render(
        ir, Partition.of(ir, Capabilities.classify(ir), CodegenOptions.MAX_NODES_PER_RUN), name);
  }

  @Test
  void aStageOverTheSourceBudgetFallsBackWithSourceBudget() {
    String source = render(simpleRegion(), "Stage_budget");
    StageCompiler.Outcome outcome = StageCompiler.compile(source, "Stage_budget", 100, 0);
    assertEquals(FallbackReason.SOURCE_BUDGET, outcome.failure());
    CodegenOptions tiny =
        new CodegenOptions(
            CodegenOptions.Mode.EAGER,
            2,
            8,
            100,
            java.time.Duration.ofSeconds(5),
            false,
            CodegenOptions.Fault.NONE,
            10_000,
            1,
            16);
    RegionCompilation region = RegionCompilation.analyze(null, simpleRegion());
    region.compile(new StageCache(4), tiny);
    assertEquals(FallbackReason.SOURCE_BUDGET, region.fallback());
  }

  @Test
  void aLongRunIsSplitIntoSeveralMethods() {
    ExpressionDescription predicate =
        call("GREATER_THAN", ref(LogicalTypeId.INT64, 0, 0), literal(LogicalTypeId.INT64, 0L));
    for (int i = 1; i < 80; i++) {
      predicate =
          call(
              "AND",
              predicate,
              call(
                  "GREATER_THAN",
                  ref(LogicalTypeId.INT64, 0, 0),
                  literal(LogicalTypeId.INT64, (long) -i)));
    }
    ExpressionStageRegion region = region(filter(1, predicate, 0));
    StageIR ir = StageIRBuilder.build(region);
    Partition partition =
        Partition.of(ir, Capabilities.classify(ir), CodegenOptions.MAX_NODES_PER_RUN);
    assertTrue(partition.runs().size() >= 3, partition.runs().size() + " runs");
    String source = StageEmitter.render(ir, partition, "Stage_split");
    assertNotNull(StageCompiler.compile(source, "Stage_split", 1_000_000, 0).factory());
  }

  @Test
  void aReferenceToAStorageOrAdapterInternalFailsCompilation() {
    for (String forbidden :
        new String[] {
          "io.github.semyonsinchenko.ladybug4j.common.memory.internal.ArrowSegments",
          "io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner",
          "java.lang.reflect.Method"
        }) {
      String source =
          inject(
              render(simpleRegion(), "Stage_forbidden"),
              "  private static final " + forbidden + " LEAK = null;\n");
      StageCompiler.Outcome outcome =
          StageCompiler.compile(source, "Stage_forbidden", 1_000_000, 0);
      assertEquals(FallbackReason.COMPILE_FAILED, outcome.failure(), forbidden);
      assertTrue(outcome.detail().contains("CompileException"), outcome.detail());
    }
  }

  @Test
  void theFieldAuditRejectsMutableStaticState() {
    String source =
        inject(render(simpleRegion(), "Stage_mutable"), "  private static long batches;\n");
    StageCompiler.Outcome outcome = StageCompiler.compile(source, "Stage_mutable", 1_000_000, 0);
    assertEquals(FallbackReason.COMPILE_FAILED, outcome.failure());
    assertTrue(outcome.detail().contains("not final"), outcome.detail());
    String instance =
        inject(
            render(simpleRegion(), "Stage_segment"),
            "  private final java.lang.foreign.MemorySegment held = null;\n");
    StageCompiler.Outcome held = StageCompiler.compile(instance, "Stage_segment", 1_000_000, 0);
    assertEquals(FallbackReason.COMPILE_FAILED, held.failure());
    assertTrue(held.detail().contains("MemorySegment"), held.detail());
  }

  @Test
  void aGeneratedClassHasOnlyFinalPrimitiveStaticsAndTheConstants() throws Exception {
    String source = render(simpleRegion(), "Stage_audit");
    StageCompiler.Outcome outcome = StageCompiler.compile(source, "Stage_audit", 1_000_000, 42);
    CompiledStageFactory factory = outcome.factory();
    assertTrue(factory.compileNanos() > 0);
    assertEquals(42, factory.renderNanos());
    assertEquals(source.length(), factory.sourceChars());
    for (Field field : factory.type().getDeclaredFields()) {
      assertTrue(Modifier.isFinal(field.getModifiers()), field.getName());
    }
    assertThrows(IllegalStateException.class, () -> StageCompiler.audit(StageCompilerTest.class));
    assertTrue(
        StageCompiler.GeneratedParentLoader.permitted(
            "io.github.semyonsinchenko.ladybug4j.codegen.runtime.StageFrame"));
    assertTrue(StageCompiler.GeneratedParentLoader.permitted(ErrorSink.class.getName()));
    assertTrue(
        StageCompiler.GeneratedParentLoader.permitted(ComparisonDefinitions.class.getName()));
    assertTrue(StageCompiler.GeneratedParentLoader.permitted(ScalarFunctions.class.getName()));
    assertTrue(!StageCompiler.GeneratedParentLoader.permitted("jdk.incubator.vector.LongVector"));
    assertTrue(!StageCompiler.GeneratedParentLoader.permitted("java.io.File"));
    assertTrue(!StageCompiler.GeneratedParentLoader.permitted("java.lang.reflect.Field"));
  }

  private static String inject(String source, String member) {
    Function<String, String> after =
        s ->
            s.replace(
                "  private final StageConstants c$;",
                "  private final StageConstants c$;\n" + member);
    return after.apply(source);
  }
}
