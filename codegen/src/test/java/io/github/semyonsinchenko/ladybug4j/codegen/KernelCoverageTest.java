package io.github.semyonsinchenko.ladybug4j.codegen;

import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.call;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.computed;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.filter;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.projection;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.ref;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.region;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.source;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.expression.ExecutionParameters;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptors;
import io.github.semyonsinchenko.ladybug4j.function.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.string.Utf8ConstantPool;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import io.github.semyonsinchenko.ladybug4j.processor.RegionHarness;
import io.github.semyonsinchenko.ladybug4j.processor.StageBindings;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The generated-stage coverage rule (design D7): every fusable scalar descriptor compiles as a
 * one-node region, flat and unflat, and equals the scalar evaluators; a stated reason or a missing
 * definition falls back visibly; and the Vector API source pin lists only the kernels a decision
 * record still allows.
 */
class KernelCoverageTest {

  /** Chunk 0 unflat and chunk 1 flat, with every physical type a scalar descriptor takes. */
  private static final List<RegionHarness.ChunkSpec> CHUNKS =
      List.of(
          new RegionHarness.ChunkSpec(
              false,
              List.of(
                  LogicalTypeId.INT64,
                  LogicalTypeId.STRING,
                  LogicalTypeId.DATE,
                  LogicalTypeId.BOOL,
                  LogicalTypeId.INTERNAL_ID,
                  LogicalTypeId.INT32,
                  LogicalTypeId.INT16,
                  LogicalTypeId.INT8,
                  LogicalTypeId.UINT64,
                  LogicalTypeId.UINT32,
                  LogicalTypeId.UINT16,
                  LogicalTypeId.UINT8,
                  LogicalTypeId.DOUBLE,
                  LogicalTypeId.FLOAT),
              List.of(),
              false),
          new RegionHarness.ChunkSpec(
              true,
              List.of(
                  LogicalTypeId.INT64,
                  LogicalTypeId.STRING,
                  LogicalTypeId.DATE,
                  LogicalTypeId.BOOL,
                  LogicalTypeId.INTERNAL_ID,
                  LogicalTypeId.INT32,
                  LogicalTypeId.INT16,
                  LogicalTypeId.INT8,
                  LogicalTypeId.UINT64,
                  LogicalTypeId.UINT32,
                  LogicalTypeId.UINT16,
                  LogicalTypeId.UINT8,
                  LogicalTypeId.DOUBLE,
                  LogicalTypeId.FLOAT),
              List.of(),
              false));

  private static final List<String> PINNED_VECTOR_API_SOURCES =
      List.of(
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/hash/"
              + "VectorHashFunctions.java",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/string/"
              + "AsciiVectorKernels.java",
          "main/src/main/java/io/github/semyonsinchenko/ladybug4j/main/MainContracts.java",
          "main/src/main/java/io/github/semyonsinchenko/ladybug4j/main/StartupValidator.java");

  @Test
  void everyFusableDescriptorCompilesFlatAndUnflatAndEqualsScalar() {
    int checked = 0;
    for (KernelDescriptor descriptor : KernelDescriptors.all()) {
      // List kernels name a fusion boundary; they run through their generated interpreter kernel.
      if (descriptor.definition().isNone() || !descriptor.unfusableReason().isEmpty()) {
        continue;
      }
      for (boolean flat : new boolean[] {false, true}) {
        ExpressionStageRegion region = filterRegion(descriptor, flat);
        RegionCompilation compiled = TestStages.compile(region);
        RegionHarness.Spec spec =
            new RegionHarness.Spec(region, CHUNKS, List.of(batch(descriptor, flat)), List.of());
        RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, 1);
        RegionHarness.Run generated = RegionHarness.run(spec, TestStages.bind(compiled), 1);
        assertNull(scalar.failure(), () -> descriptor + " scalar: " + scalar.failure());
        assertNull(generated.failure(), () -> descriptor + " generated: " + generated.failure());
        assertEquals(scalar.snapshots(), generated.snapshots(), descriptor.toString());
        assertTrue(
            generated
                    .profile()
                    .get(
                        io.github.semyonsinchenko.ladybug4j.processor.QueryProfile.Metric
                            .GENERATED_BATCHES,
                        1)
                > 0);
        checked++;
      }
    }
    assertEquals(246 * 2, checked);
  }

  /**
   * Change 120: every fusable descriptor of two or more inputs whose last input type has a constant
   * slot compiles with a query parameter as that operand, flat and unflat, and equals the scalar
   * evaluators under the same execution values.
   */
  @Test
  void everyFusableDescriptorWithAParameterOperandEqualsScalar() {
    Utf8ConstantPool strings = new Utf8ConstantPool();
    int checked = 0;
    for (KernelDescriptor descriptor : KernelDescriptors.all()) {
      if (descriptor.definition().isNone() || !descriptor.unfusableReason().isEmpty()) {
        continue;
      }
      List<PhysicalTypeId> inputs = descriptor.inputTypes();
      // A parameter as the only input would make the predicate flat; another test covers that.
      if (inputs.size() < 2) {
        continue;
      }
      PhysicalTypeId last =
          inputs.getLast() == PhysicalTypeId.ANY ? PhysicalTypeId.INT64 : inputs.getLast();
      Object value =
          switch (logical(last)) {
            case INT64 -> 3L;
            case DATE, INT32 -> 5;
            case INT16 -> (short) 3;
            case INT8 -> (byte) 3;
            // The unsigned operands are at least 1, so x - 1 never underflows.
            case UINT64 -> 1L;
            case UINT32 -> 1;
            case UINT16 -> (short) 1;
            case UINT8 -> (byte) 1;
            case BOOL -> true;
            case STRING -> strings.encode("a");
            default -> null;
          };
      if (value == null) {
        continue;
      }
      ExecutionParameters parameters = ExecutionParameters.of(new Object[] {value});
      for (boolean flat : new boolean[] {false, true}) {
        ExpressionStageRegion region = filterRegion(descriptor, flat, logical(last));
        RegionCompilation compiled = TestStages.compile(region);
        RegionHarness.Spec spec =
            new RegionHarness.Spec(region, CHUNKS, List.of(batch(descriptor, flat)), List.of());
        RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, 1, -1, parameters);
        RegionHarness.Run generated =
            RegionHarness.run(spec, TestStages.bind(compiled), 1, -1, parameters);
        assertNull(scalar.failure(), () -> descriptor + " scalar: " + scalar.failure());
        assertNull(generated.failure(), () -> descriptor + " generated: " + generated.failure());
        assertEquals(scalar.snapshots(), generated.snapshots(), descriptor + " flat " + flat);
        assertTrue(
            generated
                    .profile()
                    .get(
                        io.github.semyonsinchenko.ladybug4j.processor.QueryProfile.Metric
                            .GENERATED_BATCHES,
                        1)
                > 0,
            descriptor + " flat " + flat);
        checked++;
      }
    }
    assertTrue(checked >= 40, "checked " + checked);
  }

  /**
   * Change 121: a CASE of every integer result width compiles, flat and unflat, and equals scalar,
   * including the unsigned widths' values at and above the sign bit. Change 122 adds the floating
   * result types, with NaN, signed zeros and infinities.
   */
  @Test
  void aCaseOfEveryIntegerWidthCompilesFlatAndUnflatAndEqualsScalar() {
    for (LogicalTypeId type :
        List.of(
            LogicalTypeId.INT32,
            LogicalTypeId.INT16,
            LogicalTypeId.INT8,
            LogicalTypeId.UINT64,
            LogicalTypeId.UINT32,
            LogicalTypeId.UINT16,
            LogicalTypeId.UINT8,
            LogicalTypeId.DOUBLE,
            LogicalTypeId.FLOAT)) {
      PhysicalTypeId physical = type.physicalType();
      for (boolean flat : new boolean[] {false, true}) {
        int chunk = flat ? 1 : 0;
        ExpressionDescription x = ref(type, chunk, slot(type));
        ExpressionDescription caseExpression =
            new ExpressionDescription.Case(
                List.of(call("GREATER_THAN", x, TestRegions.literal(type, zero(physical)))),
                List.of(x),
                TestRegions.literal(type, zero(physical)),
                io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.of(type),
                TestRegions.source("case"));
        ExpressionStageRegion region =
            region(
                Set.of(1),
                filter(
                    1,
                    call("GREATER_THAN", caseExpression, TestRegions.literal(type, zero(physical))),
                    flat ? -1 : 0));
        RegionCompilation compiled = TestStages.compile(region);
        RegionHarness.Spec spec =
            new RegionHarness.Spec(
                region,
                CHUNKS,
                List.of(
                    TestStages.batch(new Random(121), CHUNKS, 256, 0, SelectionForm.ALL, 100, 15)),
                List.of());
        RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, 1);
        RegionHarness.Run generated = RegionHarness.run(spec, TestStages.bind(compiled), 1);
        assertNull(scalar.failure(), () -> type + " scalar: " + scalar.failure());
        assertNull(generated.failure(), () -> type + " generated: " + generated.failure());
        assertEquals(scalar.snapshots(), generated.snapshots(), type + " flat " + flat);
      }
    }
  }

  /** Change 121: the same shape over a signed and an unsigned width is two cached stages. */
  @Test
  void signednessSeparatesCacheKeys() {
    List<RegionCompilation> compiled = new ArrayList<>();
    for (LogicalTypeId type : List.of(LogicalTypeId.INT8, LogicalTypeId.UINT8)) {
      ExpressionDescription x = ref(type, 0, slot(type));
      compiled.add(
          TestStages.compile(
              region(
                  Set.of(1),
                  filter(1, call("GREATER_THAN", x, TestRegions.literal(type, (byte) 100)), 0))));
    }
    assertNotEquals(compiled.get(0).key, compiled.get(1).key);
  }

  /** A fixed-width CASE compiles as a one-node region, flat and unflat, and equals scalar. */
  @Test
  void aFixedWidthCaseCompilesFlatAndUnflatAndEqualsScalar() {
    for (boolean flat : new boolean[] {false, true}) {
      int chunk = flat ? 1 : 0;
      ExpressionDescription x = ref(LogicalTypeId.INT64, chunk, slot(LogicalTypeId.INT64));
      ExpressionDescription caseExpression =
          new ExpressionDescription.Case(
              List.of(call("GREATER_THAN", x, TestRegions.literal(LogicalTypeId.INT64, 0L))),
              List.of(x),
              TestRegions.literal(LogicalTypeId.INT64, 0L),
              io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.INT64,
              TestRegions.source("case"));
      ExpressionStageRegion region =
          region(
              Set.of(1),
              filter(
                  1,
                  call(
                      "GREATER_THAN",
                      caseExpression,
                      TestRegions.literal(LogicalTypeId.INT64, 100L)),
                  flat ? -1 : 0));
      RegionCompilation compiled = TestStages.compile(region);
      RegionHarness.Spec spec =
          new RegionHarness.Spec(
              region,
              CHUNKS,
              List.of(
                  TestStages.batch(new Random(119), CHUNKS, 256, 0, SelectionForm.ALL, 100, 15)),
              List.of());
      RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, 1);
      RegionHarness.Run generated = RegionHarness.run(spec, TestStages.bind(compiled), 1);
      assertNull(scalar.failure(), () -> "scalar: " + scalar.failure());
      assertNull(generated.failure(), () -> "generated: " + generated.failure());
      assertEquals(scalar.snapshots(), generated.snapshots(), "flat " + flat);
      assertTrue(
          generated
                  .profile()
                  .get(
                      io.github.semyonsinchenko.ladybug4j.processor.QueryProfile.Metric
                          .GENERATED_BATCHES,
                      1)
              > 0,
          "flat " + flat);
    }
  }

  /** A one-node filter region over the descriptor's physical input types. */
  private static ExpressionStageRegion filterRegion(KernelDescriptor descriptor, boolean flat) {
    return filterRegion(descriptor, flat, null);
  }

  /**
   * A one-node filter region over the descriptor's physical input types; with {@code parameter}
   * non-null, the last input is query parameter 0 of that type instead of a column.
   */
  private static ExpressionStageRegion filterRegion(
      KernelDescriptor descriptor, boolean flat, LogicalTypeId parameter) {
    List<ExpressionDescription> children = new ArrayList<>();
    List<PhysicalTypeId> inputs = descriptor.inputTypes();
    for (int i = 0; i < inputs.size(); i++) {
      PhysicalTypeId type =
          inputs.get(i) == PhysicalTypeId.ANY ? PhysicalTypeId.INT64 : inputs.get(i);
      LogicalTypeId logical = logical(type);
      if (parameter != null && i == inputs.size() - 1) {
        children.add(
            new ExpressionDescription.Parameter(
                io.github.semyonsinchenko.ladybug4j.common.types.LogicalType.of(logical),
                0,
                TestRegions.source("$p")));
        continue;
      }
      int chunk = flat ? 1 : 0;
      int slot = slot(logical);
      children.add(ref(logical, chunk, slot));
    }
    ExpressionDescription call =
        call(
            functionName(descriptor.implementation()),
            children.toArray(ExpressionDescription[]::new));
    ExpressionDescription predicate =
        descriptor.outputType() == PhysicalTypeId.BOOL
            ? call
            : call(
                "GREATER_THAN",
                call,
                TestRegions.literal(
                    descriptor.implementation() == ScalarImplementation.TO_DATE
                        ? LogicalTypeId.DATE
                        : logical(descriptor.outputType()),
                    zero(descriptor.outputType())));
    if (flat) {
      return region(Set.of(1), filter(1, predicate, -1));
    }
    return region(Set.of(1), filter(1, predicate, 0));
  }

  /** Zero in the runtime constant form of an integer width. */
  private static Object zero(PhysicalTypeId type) {
    if (type == PhysicalTypeId.DOUBLE) {
      return 0.0;
    }
    if (type == PhysicalTypeId.FLOAT) {
      return 0.0f;
    }
    return switch (type.width()) {
      case 8 -> 0L;
      case 4 -> 0;
      case 2 -> (short) 0;
      default -> (byte) 0;
    };
  }

  /** A small non-zero value in the runtime form of an integer width, so no kernel fails. */
  private static Object small(PhysicalTypeId type, int row) {
    long value = row % 9 + 1;
    if (type == PhysicalTypeId.DOUBLE) {
      // Halves exercise the casts' half-even rounding.
      return value + 0.5;
    }
    if (type == PhysicalTypeId.FLOAT) {
      return value + 0.5f;
    }
    return switch (type.width()) {
      case 8 -> value;
      case 4 -> (int) value;
      case 2 -> (short) value;
      default -> (byte) value;
    };
  }

  private static RegionHarness.Batch batch(KernelDescriptor descriptor, boolean flat) {
    RegionHarness.Batch batch =
        TestStages.batch(
            new Random(descriptor.implementation().ordinal() * 31L + (flat ? 1 : 0)),
            CHUNKS,
            256,
            0,
            SelectionForm.ALL,
            100,
            15);
    // Arithmetic over one column computes x op x: keep the values non-zero and small, so this
    // coverage run never overflows or divides by zero; the failure paths have their own tests.
    if (descriptor.outputType() == PhysicalTypeId.INT64) {
      for (RegionHarness.ChunkBatch chunk : batch.chunks()) {
        Object[] longs = chunk.values()[0];
        for (int row = 0; row < longs.length; row++) {
          if (longs[row] != null) {
            longs[row] = (long) (row % 97) - 48 == 0 ? 7L : (long) (row % 97) - 48;
          }
        }
      }
    }
    // The other integer widths' arithmetic and casts read small positive values, which fit every
    // width, so this coverage run never fails; the failure paths have their own tests.
    if (descriptor.implementation() != ScalarImplementation.TO_DATE
        && descriptor.outputType() != PhysicalTypeId.BOOL) {
      for (PhysicalTypeId input : descriptor.inputTypes()) {
        boolean cast = descriptor.implementation().name().startsWith("CAST_TO_");
        if ((input == PhysicalTypeId.INT64 && !cast)
            || !GeneratedRegionStage.isFixedWidthValue(input)) {
          continue;
        }
        for (RegionHarness.ChunkBatch chunk : batch.chunks()) {
          Object[] values = chunk.values()[slot(logical(input))];
          for (int row = 0; row < values.length; row++) {
            if (values[row] != null) {
              values[row] = small(input, row);
            }
          }
        }
      }
    }
    if (descriptor.implementation() == ScalarImplementation.TO_DATE) {
      for (RegionHarness.ChunkBatch chunk : batch.chunks()) {
        Object[] strings = chunk.values()[1];
        for (int row = 0; row < strings.length; row++) {
          if (strings[row] != null) {
            strings[row] = "2010-01-0" + (row % 9 + 1);
          }
        }
      }
    }
    return batch;
  }

  private static String functionName(ScalarImplementation implementation) {
    return switch (implementation) {
      case TO_DATE -> "DATE";
      case ADD -> "+";
      case SUBTRACT -> "-";
      case MULTIPLY -> "*";
      case DIVIDE -> "/";
      case MODULO -> "%";
      case CAST_TO_INT64 -> "TO_INT64";
      case CAST_TO_INT32 -> "TO_INT32";
      case CAST_TO_INT16 -> "TO_INT16";
      case CAST_TO_INT8 -> "TO_INT8";
      case CAST_TO_UINT64 -> "TO_UINT64";
      case CAST_TO_UINT32 -> "TO_UINT32";
      case CAST_TO_UINT16 -> "TO_UINT16";
      case CAST_TO_UINT8 -> "TO_UINT8";
      case CAST_TO_DOUBLE -> "TO_DOUBLE";
      case CAST_TO_FLOAT -> "TO_FLOAT";
      case POWER -> "^";
      case EQUALS,
          NOT_EQUALS,
          LESS_THAN,
          LESS_THAN_EQUALS,
          GREATER_THAN,
          GREATER_THAN_EQUALS,
          AND,
          OR,
          NOT,
          IS_NOT_NULL,
          IS_NULL,
          NEGATE,
          CONTAINS ->
          implementation.name();
      case UNIMPLEMENTED,
          COUNT,
          SUM,
          AVG,
          MIN,
          MAX,
          LIST_CREATION,
          ARRAY_VALUE,
          LIST_SIZE,
          LIST_EXTRACT,
          LIST_SLICE,
          LIST_CONTAINS,
          LIST_POSITION,
          LIST_CONCAT,
          LIST_APPEND,
          LIST_PREPEND,
          LIST_REVERSE,
          RANGE,
          LIST_TRANSFORM,
          LIST_FILTER,
          STRUCT_PACK,
          STRUCT_EXTRACT,
          MAP_CREATION,
          MAP_EXTRACT,
          MAP_KEYS,
          MAP_VALUES,
          UNION_VALUE,
          UNION_TAG,
          UNION_EXTRACT,
          LABEL,
          PATTERN_PACK,
          QUANTIFIER_ALL,
          QUANTIFIER_ANY,
          QUANTIFIER_NONE,
          QUANTIFIER_SINGLE,
          PATH_PACK,
          PATH_NODES,
          PATH_RELS,
          IS_TRAIL,
          IS_ACYCLIC,
          PROPERTIES ->
          throw new IllegalArgumentException(implementation + " is not fusable");
    };
  }

  private static LogicalTypeId logical(PhysicalTypeId type) {
    return switch (type) {
      case BOOL -> LogicalTypeId.BOOL;
      case INT64 -> LogicalTypeId.INT64;
      // A physical INT32 kernel serves both DATE and INT32 comparisons; INT32 also has arithmetic.
      case INT32 -> LogicalTypeId.INT32;
      case INT16 -> LogicalTypeId.INT16;
      case INT8 -> LogicalTypeId.INT8;
      case UINT64 -> LogicalTypeId.UINT64;
      case UINT32 -> LogicalTypeId.UINT32;
      case UINT16 -> LogicalTypeId.UINT16;
      case UINT8 -> LogicalTypeId.UINT8;
      case DOUBLE -> LogicalTypeId.DOUBLE;
      case FLOAT -> LogicalTypeId.FLOAT;
      case STRING -> LogicalTypeId.STRING;
      case INTERNAL_ID -> LogicalTypeId.INTERNAL_ID;
      default -> throw new IllegalArgumentException("no logical type for " + type);
    };
  }

  private static int slot(LogicalTypeId type) {
    return switch (type) {
      case INT64 -> 0;
      case STRING -> 1;
      case DATE -> 2;
      case BOOL -> 3;
      case INTERNAL_ID -> 4;
      case INT32 -> 5;
      case INT16 -> 6;
      case INT8 -> 7;
      case UINT64 -> 8;
      case UINT32 -> 9;
      case UINT16 -> 10;
      case UINT8 -> 11;
      case DOUBLE -> 12;
      case FLOAT -> 13;
      default -> throw new IllegalArgumentException("no slot for " + type);
    };
  }

  @Test
  void aStatedReasonFallsBackWithTheReasonInTheExplainReport() {
    ExpressionDescription.Function real =
        call("GREATER_THAN", ref(LogicalTypeId.INT64, 0, 0), ref(LogicalTypeId.INT64, 0, 0));
    KernelDescriptor unfusable =
        new KernelDescriptor(
            real.kernel().implementation(),
            real.kernel().definition(),
            real.kernel().inputTypes(),
            real.kernel().outputType(),
            real.kernel().nullRule(),
            real.kernel().errorBehavior(),
            real.kernel().sideEffect(),
            real.kernel().capability(),
            real.kernel().costPerRow(),
            real.kernel().kernelVersion(),
            real.kernel().kernelAbiVersion(),
            "measured too slow on this shape",
            real.kernel().nativeSource());
    ExpressionDescription.Function changed =
        new ExpressionDescription.Function(
            real.overload(), unfusable, real.children(), real.type(), real.source());
    ExpressionStageRegion region = region(filter(1, changed, 0));
    StatementStages stages =
        new CodegenBackend(CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER))
            .prepare(
                RegionHarness.plan(
                    new RegionHarness.Spec(region, CHUNKS, List.of(batchFor(region)), List.of())));
    String report = stages.explain();
    assertTrue(report.contains("measured too slow on this shape"), report);
    assertEquals("UNSUPPORTED_NODE", stages.regionStatus().get(1));
    assertTrue(stages.bindingsForExecution().isEmpty());
  }

  @Test
  void anOperationWithoutADefinitionFallsBackWithNoKernelDefinition() {
    var countOverload =
        io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry.builtIn()
            .lookup("COUNT")
            .orElseThrow()
            .matchAggregate(List.of(LogicalTypeId.INT64), false);
    KernelDescriptor aggregate = KernelDescriptors.forOverload(countOverload).orElseThrow();
    ExpressionDescription.Function noDefinition =
        new ExpressionDescription.Function(
            countOverload,
            aggregate,
            List.of(ref(LogicalTypeId.INT64, 0, 0)),
            LogicalTypeId.INT64,
            source("COUNT(c0.0)"));
    ExpressionStageRegion region =
        region(Set.of(1), projection(1, computed(noDefinition, 0, 5, false)));
    StatementStages stages =
        new CodegenBackend(CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER))
            .prepare(
                RegionHarness.plan(
                    new RegionHarness.Spec(
                        region,
                        CHUNKS,
                        List.of(batchFor(region)),
                        List.of(
                            new io.github.semyonsinchenko.ladybug4j.expression.DataPos(0, 5)))));
    String report = stages.explain();
    assertTrue(report.contains("no kernel definition"), report);
    assertEquals("UNSUPPORTED_NODE", stages.regionStatus().get(1));
  }

  private static RegionHarness.Batch batchFor(ExpressionStageRegion region) {
    return TestStages.batch(new Random(9), CHUNKS, 128, 0, SelectionForm.ALL, 100, 10);
  }

  @Test
  void vectorApiSourcesEqualThePin() throws IOException {
    String property = System.getProperty("ladybug4j.scanSourceRoots");
    assertTrue(
        property != null, "ladybug4j.scanSourceRoots is not set by codegen/build.gradle.kts");
    Path rootDir = Path.of(System.getProperty("ladybug4j.rootDir", ".")).toAbsolutePath();
    SortedSet<String> actual = new TreeSet<>();
    int scanned = 0;
    for (String root : property.split(File.pathSeparator)) {
      Path dir = Path.of(root);
      assertTrue(Files.isDirectory(dir), "missing source root: " + dir);
      List<Path> sources;
      try (Stream<Path> walk = Files.walk(dir)) {
        sources = walk.filter(path -> path.toString().endsWith(".java")).toList();
      }
      for (Path source : sources) {
        scanned++;
        if (Files.readString(source, StandardCharsets.UTF_8).contains("jdk.incubator.vector")) {
          actual.add(rootDir.relativize(source.toAbsolutePath()).toString());
        }
      }
    }
    assertTrue(scanned > 100, "only " + scanned + " production sources scanned");
    assertEquals(new TreeSet<>(PINNED_VECTOR_API_SOURCES), actual, "Vector API source list");
  }
}
