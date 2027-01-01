package io.github.semyonsinchenko.ladybug4j.codegen;

import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.call;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.computed;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.filter;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.literal;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.projection;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.ref;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.region;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ComparisonDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.function.scalar.ScalarFunctions;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassTransform;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The bytecode budget, method splitting, the constant-pool allowlist, and the field audit. */
class StageCompilerTest {

  private static ExpressionStageRegion simpleRegion() {
    return region(
        filter(
            1,
            call("GREATER_THAN", ref(LogicalTypeId.INT64, 0, 0), literal(LogicalTypeId.INT64, 5L)),
            0));
  }

  private static RegionCompilation analyzed(ExpressionStageRegion region) {
    RegionCompilation compilation = RegionCompilation.analyze(null, region);
    assertTrue(compilation.eligible(), String.valueOf(compilation.analysisDetail));
    return compilation;
  }

  private static byte[] emit(ExpressionStageRegion region, boolean denseLoops) {
    RegionCompilation compilation = analyzed(region);
    return StageBytecodeEmitter.emit(compilation.ir, compilation.partition, "Stage_t", denseLoops);
  }

  private static CodegenOptions withBudget(int maxMethodBytes) {
    return new CodegenOptions(
        CodegenOptions.Mode.EAGER,
        2,
        8,
        maxMethodBytes,
        Duration.ofSeconds(5),
        false,
        CodegenOptions.Fault.NONE,
        CodegenOptions.DEFAULT_ADAPTIVE_TIME_BUDGET,
        1,
        16,
        CodegenOptions.WarmUp.RUNS,
        false);
  }

  /**
   * A projection of 64 checked {@code x * y + i} values over one row domain: 128 fallible nodes in
   * two runs of the partition's node cap, so each run method holds 64 nodes.
   */
  private static ExpressionStageRegion oversizedRegion() {
    List<ExpressionStageRegion.Computed> computed = new ArrayList<>();
    for (int i = 0; i < 64; i++) {
      computed.add(
          computed(
              call(
                  "+",
                  call("*", ref(LogicalTypeId.INT64, 0, 0), ref(LogicalTypeId.INT64, 0, 1)),
                  literal(LogicalTypeId.INT64, (long) i)),
              0,
              2 + i,
              false));
    }
    return region(projection(1, computed.toArray(ExpressionStageRegion.Computed[]::new)));
  }

  @Test
  void aStageOverTheBytecodeBudgetFallsBackWithBytecodeBudget() {
    RegionCompilation compilation = analyzed(simpleRegion());
    StageCompiler.Outcome outcome =
        StageCompiler.compile(compilation.ir, compilation.partition, "Stage_budget", 10);
    assertEquals(FallbackReason.BYTECODE_BUDGET, outcome.failure());
    assertTrue(outcome.detail().contains("set-bit loop only"), outcome.detail());
    assertTrue(outcome.classBytes() > 0);
    RegionCompilation region = RegionCompilation.analyze(null, simpleRegion());
    region.compile(new StageCache(4), withBudget(10));
    assertEquals(FallbackReason.BYTECODE_BUDGET, region.fallback());
  }

  /**
   * Spec scenario "Stage split to the method size": the 128-node projection, whose methods exceed
   * the budget even with the set-bit loop at 64 nodes per run, compiles under the default options
   * from a partition with fewer nodes per run, with its dense loops, every method within the split
   * size.
   */
  @Test
  void anOversizedRegionIsPartitionedAgainWithFewerNodesPerRun() {
    int setBit = StageCompiler.largestMethod(emit(oversizedRegion(), false));
    assertTrue(setBit > CodegenOptions.HUGE_METHOD_LIMIT, setBit + " bytes");
    RegionCompilation region = RegionCompilation.analyze(null, oversizedRegion());
    region.compile(
        new StageCache(4), CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER));
    assertTrue(region.generated(), region.compileDetail);
    Partition bound = region.stage.partition;
    assertTrue(
        bound.runs().size() > region.partition.runs().size(),
        bound.runs().size() + " runs against " + region.partition.runs().size());
    byte[] dense = StageBytecodeEmitter.emit(region.ir, bound, region.key.className(), true);
    assertEquals(dense.length, region.classBytes);
    int largest = StageCompiler.largestMethod(dense);
    assertTrue(largest <= CodegenOptions.SPLIT_METHOD_BYTES, largest + " bytes");
  }

  /** A region whose methods fit the split size binds the partition made at analysis. */
  @Test
  void aRegionWithinTheSplitSizeKeepsItsAnalyzedPartition() {
    RegionCompilation region = RegionCompilation.analyze(null, simpleRegion());
    region.compile(
        new StageCache(4), CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER));
    assertTrue(region.generated(), region.compileDetail);
    assertTrue(region.stage.partition == region.partition);
  }

  @Test
  void aStageOverTheBudgetWithDenseLoopsKeepsOnlyItsSetBitLoop() {
    int dense = StageCompiler.largestMethod(emit(simpleRegion(), true));
    int setBit = StageCompiler.largestMethod(emit(simpleRegion(), false));
    assertTrue(setBit < dense, setBit + " < " + dense);
    RegionCompilation compilation = analyzed(simpleRegion());
    StageCompiler.Outcome outcome =
        StageCompiler.compile(compilation.ir, compilation.partition, "Stage_t", setBit);
    assertNotNull(outcome.factory(), outcome::detail);
    assertEquals(emit(simpleRegion(), false).length, outcome.classBytes());
    StageCompiler.Outcome full =
        StageCompiler.compile(compilation.ir, compilation.partition, "Stage_t", dense);
    assertEquals(emit(simpleRegion(), true).length, full.classBytes());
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
    RegionCompilation compilation = analyzed(region(filter(1, predicate, 0)));
    assertTrue(compilation.partition.runs().size() >= 3, compilation.partition.runs().size() + "");
    StageCompiler.Outcome outcome =
        StageCompiler.compile(
            compilation.ir, compilation.partition, "Stage_split", CodegenOptions.HUGE_METHOD_LIMIT);
    assertNotNull(outcome.factory(), outcome::detail);
    long runMethods =
        ClassShapes.model(emit(region(filter(1, predicate, 0)), true)).methods().stream()
            .filter(method -> method.methodName().stringValue().matches("run\\d+"))
            .count();
    assertEquals(compilation.partition.runs().size(), runMethods);
  }

  /** Spec scenario "Forbidden reference". */
  @Test
  void aReferenceToAStorageOrAdapterInternalFailsTheConstantPoolCheck() {
    for (String forbidden :
        new String[] {
          "io.github.semyonsinchenko.ladybug4j.common.memory.internal.NativeMemory",
          "io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner",
          "java.lang.reflect.Method",
          "jdk.incubator.vector.LongVector"
        }) {
      byte[] bytes =
          withField(
              emit(simpleRegion(), true),
              "LEAK",
              ClassDesc.of(forbidden),
              ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC | ClassFile.ACC_FINAL);
      StageCompiler.Outcome outcome = StageCompiler.define(bytes, "Stage_t", 0);
      assertEquals(FallbackReason.COMPILE_FAILED, outcome.failure(), forbidden);
      assertTrue(
          outcome.detail().contains("forbidden constant-pool class reference"), outcome.detail());
    }
  }

  @Test
  void theFieldAuditRejectsMutableStaticStateAndHeldSegments() {
    byte[] mutable =
        withField(
            emit(simpleRegion(), true),
            "batches",
            ConstantDescs.CD_long,
            ClassFile.ACC_PRIVATE | ClassFile.ACC_STATIC);
    StageCompiler.Outcome outcome = StageCompiler.define(mutable, "Stage_t", 0);
    assertEquals(FallbackReason.COMPILE_FAILED, outcome.failure());
    assertTrue(outcome.detail().contains("not final"), outcome.detail());
    byte[] segment =
        withField(
            emit(simpleRegion(), true),
            "held",
            ClassDesc.of("java.lang.foreign.MemorySegment"),
            ClassFile.ACC_PRIVATE | ClassFile.ACC_FINAL);
    StageCompiler.Outcome held = StageCompiler.define(segment, "Stage_t", 0);
    assertEquals(FallbackReason.COMPILE_FAILED, held.failure());
    assertTrue(held.detail().contains("MemorySegment"), held.detail());
  }

  @Test
  void aGeneratedClassHasOnlyFinalPrimitiveStaticsAndTheConstants() {
    byte[] bytes = emit(simpleRegion(), true);
    StageCompiler.Outcome outcome = StageCompiler.define(bytes, "Stage_t", 42);
    CompiledStageFactory factory = outcome.factory();
    assertNotNull(factory, outcome::detail);
    assertTrue(factory.compileNanos() > 0);
    assertEquals(42, factory.renderNanos());
    assertEquals(bytes.length, factory.classBytes());
    assertTrue(factory.type().isHidden());
    for (Field field : factory.type().getDeclaredFields()) {
      assertTrue(Modifier.isFinal(field.getModifiers()), field.getName());
    }
    assertThrows(IllegalStateException.class, () -> StageCompiler.audit(StageCompilerTest.class));
    assertTrue(
        StageCompiler.permitted("io.github.semyonsinchenko.ladybug4j.codegen.runtime.StageFrame"));
    assertTrue(StageCompiler.permitted(ErrorSink.class.getName()));
    assertTrue(StageCompiler.permitted(FunctionValueException.class.getName()));
    assertTrue(StageCompiler.permitted(ComparisonDefinitions.class.getName()));
    assertTrue(StageCompiler.permitted("java.lang.foreign.MemorySegment"));
    assertFalse(StageCompiler.permitted(ScalarFunctions.class.getName()));
    assertFalse(StageCompiler.permitted("jdk.incubator.vector.LongVector"));
    assertFalse(StageCompiler.permitted("java.io.File"));
    assertFalse(StageCompiler.permitted("java.lang.reflect.Field"));
    assertFalse(StageCompiler.permitted("java.util.HashMap"));
  }

  /** A generated stage over a decimal multiplication names its definition class only. */
  @Test
  void aStageReferencesOnlyTheDefinitionClassesItCalls() {
    LogicalType d92 = LogicalType.decimal(9, 2);
    byte[] bytes =
        emit(
            region(
                filter(
                    1,
                    TestRegions.call(
                        "GREATER_THAN",
                        LogicalType.BOOL,
                        TestRegions.ref(d92, 0, 0),
                        TestRegions.ref(d92, 0, 1)),
                    0)),
            true);
    for (String text : ClassShapes.poolTexts(bytes)) {
      if (text.startsWith("io/github/semyonsinchenko/ladybug4j/function/kernel/")
          && !text.contains(";")) {
        assertTrue(text.endsWith("Definitions") || text.endsWith("ErrorSink"), text);
      }
    }
  }

  private static byte[] withField(byte[] bytes, String name, ClassDesc type, int flags) {
    return ClassFile.of()
        .transformClass(
            ClassFile.of().parse(bytes),
            ClassTransform.endHandler(builder -> builder.withField(name, type, flags)));
  }
}
