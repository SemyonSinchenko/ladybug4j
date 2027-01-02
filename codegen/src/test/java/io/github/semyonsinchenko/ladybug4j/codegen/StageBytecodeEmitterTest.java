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
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.function.KernelMethod;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import io.github.semyonsinchenko.ladybug4j.processor.RegionHarness;
import io.github.semyonsinchenko.ladybug4j.processor.StageBindings;
import java.io.IOException;
import java.lang.classfile.CodeElement;
import java.lang.classfile.Instruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The stage emitter emits trusted classes: no literal, identifier or source text in the class
 * bytes, and every operation an {@code invokestatic} of its definition method.
 */
class StageBytecodeEmitterTest {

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

  /** One region per shape: every comparison, type, and operand flatness, and the mixed region. */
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

  private static byte[] emit(StageIR ir, String name) {
    return emit(ir, name, true);
  }

  private static byte[] emit(StageIR ir, String name, boolean vectorFlavors) {
    var classes = Capabilities.classify(ir);
    Partition partition = Partition.of(ir, classes, CodegenOptions.MAX_NODES_PER_RUN);
    assertNull(partition.ineligible(), ir.canonical());
    return StageBytecodeEmitter.emit(ir, partition, name, true, vectorFlavors);
  }

  /** Every text of the class: its constant pool's UTF-8 entries and constant values. */
  private static String classText(byte[] bytes) {
    return String.join("\n", ClassShapes.poolTexts(bytes))
        + "\n"
        + String.join("\n", ClassShapes.poolValues(bytes))
        + "\n"
        + new String(bytes, StandardCharsets.ISO_8859_1);
  }

  @Test
  void aStringParameterNeverEntersTheGeneratedClass() {
    String hostile = "\"; } /* */ System.exit(1); //";
    ExpressionStageRegion region =
        TestRegions.region(
            TestRegions.filter(
                1,
                TestRegions.call(
                    "CONTAINS",
                    TestRegions.ref(LogicalTypeId.STRING, 0, 0),
                    new ExpressionDescription.Parameter(
                        io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.STRING,
                        0,
                        TestRegions.source(hostile))),
                0));
    StageIR ir = StageIRBuilder.build(region);
    byte[] bytes = emit(ir, "Stage_parameter");
    String text = classText(bytes);
    assertTrue(!text.contains(hostile) && !text.contains("System.exit"));
    assertTrue(
        ClassShapes.invoked(bytes).contains("StageConstants.utf8Length"),
        "the parameter's length comes from its slot");
  }

  @Test
  void everyShapeEmitsATrustedPlainJavaClassAndDefinesIt() {
    int compiled = 0;
    for (ExpressionStageRegion region : templateRegions()) {
      StageIR ir = StageIRBuilder.build(region);
      byte[] bytes = emit(ir, "Stage_template" + compiled);
      String text = classText(bytes);
      for (String forbidden : forbiddenText(region)) {
        assertFalse(text.contains(forbidden), forbidden + " leaked into the class");
      }
      for (String value : List.of("1234567", "7654")) {
        assertFalse(ClassShapes.poolValues(bytes).contains(value), value + " in the pool");
        assertFalse(
            ClassShapes.loadedIntegers(bytes).contains(Long.parseLong(value)),
            value + " loaded by an instruction");
      }
      assertFalse(text.contains("jdk/incubator/vector"), "Vector API in the class");
      StageCompiler.Outcome outcome = StageCompiler.define(bytes, "Stage_template" + compiled, 0);
      assertNotNull(outcome.factory(), outcome::detail);
      compiled++;
    }
    assertEquals(6 * 5 * 4 + 1, compiled);
  }

  @Test
  void everyRunMethodCallsItsDefinitionMethods() {
    for (ExpressionStageRegion region : templateRegions()) {
      StageIR ir = StageIRBuilder.build(region);
      List<String> invoked = ClassShapes.invoked(emit(ir, "Stage_calls"));
      for (StageIR.Node node : ir.nodes()) {
        if (node.op() != StageIR.Op.CALL) {
          continue;
        }
        KernelMethod definition = node.kernel().definition();
        assertTrue(
            invoked.contains(definition.owner() + "." + definition.method()),
            definition.reference() + " not called: " + invoked);
      }
    }
  }

  /**
   * Spec scenario "Operation comes from the definition": the stages of {@code x < 100} and {@code x
   * > 100} have the same instructions but the definition method they call, so the comparison is the
   * call and no instruction of the stage's own.
   */
  @Test
  void theOperationIsOnlyTheCallOfItsDefinition() {
    List<String> less = instructions(comparison("LESS_THAN"));
    List<String> greater = instructions(comparison("GREATER_THAN"));
    assertTrue(less.contains("INVOKESTATIC ComparisonDefinitions.lessThanInt64"), less::toString);
    assertEquals(
        less,
        greater.stream()
            .map(
                instruction ->
                    instruction.replace(
                        "ComparisonDefinitions.greaterThanInt64",
                        "ComparisonDefinitions.lessThanInt64"))
            .toList());
  }

  /**
   * With the flavor, a comparison filter also calls {@code VectorFlavors} for whole words, through
   * the method of its operator, and two comparisons differ only in that method and their definition
   * calls: no operator code is passed, so a flavor method compiled on its own keeps a constant
   * comparison.
   */
  @Test
  void theFlavorCallsTheMethodOfItsOperator() {
    List<String> less = instructions(comparison("LESS_THAN", true));
    List<String> greater = instructions(comparison("GREATER_THAN", true));
    assertTrue(less.contains("INVOKESTATIC VectorFlavors.compareInt64WordLt"), less::toString);
    assertTrue(less.contains("INVOKESTATIC ComparisonDefinitions.lessThanInt64"), less::toString);
    assertEquals(less.size(), greater.size());
    int flavorCalls = 0;
    for (int i = 0; i < less.size(); i++) {
      String a = less.get(i);
      String b = greater.get(i);
      if (a.equals(b)) {
        continue;
      }
      if (a.equals("INVOKESTATIC VectorFlavors.compareInt64WordLt")) {
        assertEquals("INVOKESTATIC VectorFlavors.compareInt64WordGt", b);
        flavorCalls++;
      } else {
        assertEquals(
            "INVOKESTATIC ComparisonDefinitions.lessThanInt64", a, () -> less + "\n" + greater);
        assertEquals("INVOKESTATIC ComparisonDefinitions.greaterThanInt64", b);
      }
    }
    assertEquals(1, flavorCalls, () -> less + "\n" + greater);
  }

  /** The comparison filter's class in its scalar form, without the Vector API flavor. */
  private static byte[] comparison(String name) {
    return comparison(name, false);
  }

  private static byte[] comparison(String name, boolean vectorFlavors) {
    return emit(
        StageIRBuilder.build(
            region(
                filter(
                    1,
                    call(name, ref(LogicalTypeId.INT64, 0, 0), literal(LogicalTypeId.INT64, 100L)),
                    0))),
        "Stage_comparison",
        vectorFlavors);
  }

  /** The run methods' instructions: opcode names, and the target of each call. */
  private static List<String> instructions(byte[] bytes) {
    List<String> out = new ArrayList<>();
    for (CodeElement element : ClassShapes.runInstructions(bytes)) {
      if (element instanceof InvokeInstruction invoke) {
        String owner = invoke.owner().asInternalName();
        out.add(
            invoke.opcode()
                + " "
                + owner.substring(owner.lastIndexOf('/') + 1)
                + "."
                + invoke.name().stringValue());
      } else if (element instanceof Instruction instruction) {
        out.add(instruction.opcode().name());
      }
    }
    return out;
  }

  @Test
  void aHostileLiteralStaysInItsSlotAndTheStageReturnsTheScalarResult() {
    ExpressionStageRegion region =
        region(filter(1, call("EQUALS", ref(LogicalTypeId.STRING, 0, 1), string(HOSTILE)), 0));
    RegionCompilation compiled = TestStages.compile(region);
    String text = classText(ClassShapes.bytes(compiled, "Stage_hostile"));
    assertFalse(text.contains(HOSTILE));
    assertFalse(text.contains("System.exit"));
    assertEquals(
        HOSTILE,
        new String(
            ((io.github.semyonsinchenko.ladybug4j.function.model.Utf8Constant)
                    compiled.ir.slots().getFirst().value())
                .copyBytes(),
            StandardCharsets.UTF_8));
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
  void nonAsciiContainmentEqualsScalar() {
    ExpressionStageRegion region =
        region(filter(1, call("CONTAINS", ref(LogicalTypeId.STRING, 0, 1), string("é")), 0));
    RegionHarness.Batch batch =
        TestStages.batch(
            new Random(4), GeneratedRegionStateTest.CHUNKS, 512, 0, SelectionForm.ALL, 100, 0);
    Object[] names = batch.chunks().getFirst().values()[1];
    String[] words = {"café", "cafe", "éa", "日本é", "x"};
    for (int row = 0; row < names.length; row++) {
      names[row] = words[row % words.length];
    }
    RegionHarness.Spec spec =
        new RegionHarness.Spec(region, GeneratedRegionStateTest.CHUNKS, List.of(batch), List.of());
    RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, 1);
    RegionHarness.Run generated =
        RegionHarness.run(spec, TestStages.bind(TestStages.compile(region)), 1);
    assertEquals(scalar.snapshots(), generated.snapshots());
    assertFalse(generated.snapshots().isEmpty());
  }

  @Test
  void literalValuesShareOneGeneratedClass() {
    CodegenOptions options = CodegenOptions.defaults();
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
            options);
    assertEquals(five, nine);
    assertEquals(five.className(), nine.className());
    StageCache cache = new StageCache(4);
    RegionCompilation first = literalFilter(5L);
    RegionCompilation second = literalFilter(9L);
    for (RegionCompilation compilation : List.of(first, second)) {
      compilation.compile(cache, options);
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
                0)));
  }

  private static List<Object> constants(RegionCompilation compilation) {
    List<Object> values = new ArrayList<>();
    for (StageIR.Slot slot : compilation.ir.slots()) {
      values.add(slot.value());
    }
    return values;
  }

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
    List<Long> loaded = ClassShapes.loadedIntegers(emit(ir, "Stage_positions"));
    assertFalse(loaded.contains(9L) || loaded.contains(3L), loaded::toString);
  }

  @Test
  void theLoopRenderersMentionNoOperation() throws IOException {
    Path root = Path.of(System.getProperty("ladybug4j.rootDir", ".."));
    List<Path> sources =
        List.of(
            root.resolve(
                "codegen/src/main/java/io/github/semyonsinchenko/ladybug4j/codegen/"
                    + "StageBytecodeEmitter.java"),
            root.resolve(
                "expression/src/kernelGen/java/io/github/semyonsinchenko/ladybug4j/expression/"
                    + "InterpreterKernelGenerator.java"),
            root.resolve(
                "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/kernel/"
                    + "KernelEmitter.java"));
    for (Path source : sources) {
      String text = Files.readString(source);
      assertFalse(text.contains("ScalarImplementation"), source.toString());
      for (String method :
          List.of(
              "equalsInt64",
              "notEqualsInt64",
              "lessThanInt64",
              "greaterThanInt64",
              "equalsString",
              "lessThanString",
              "equalsBool",
              "compareInternalIds")) {
        assertFalse(text.contains(method), source + " names " + method);
      }
    }
  }
}
