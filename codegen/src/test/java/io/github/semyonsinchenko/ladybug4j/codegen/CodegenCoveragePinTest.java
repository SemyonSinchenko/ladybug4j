package io.github.semyonsinchenko.ladybug4j.codegen;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.function.ErrorBehavior;
import io.github.semyonsinchenko.ladybug4j.function.KernelDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.NullRule;
import io.github.semyonsinchenko.ladybug4j.function.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.SideEffect;
import io.github.semyonsinchenko.ladybug4j.function.VectorCapability;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The generated-stage coverage freeze (spec requirement “Generated-stage coverage freeze”): the
 * operation, first-input physical type, and flatness combinations that {@link Capabilities} does
 * not classify {@code UNSUPPORTED}, and the production sources that reference the Vector API, equal
 * the pinned lists. Growing or shrinking either set is a spec delta that updates this pin. Change
 * 105 replaces this test with its own coverage rule.
 *
 * <p>A fix inside an existing template does not touch the pin; a new {@link ScalarImplementation}
 * that the classifier places in {@code UNSUPPORTED} passes it unchanged.
 */
class CodegenCoveragePinTest {

  private static final String FREEZE =
      "generated-stage coverage is frozen from change 100 until change 105 lands; changing it"
          + " needs a spec delta that updates this pin";

  /** “OPERATION TYPE flat|unflat”, sorted: every combination not classified UNSUPPORTED. */
  private static final String PINNED_COVERAGE =
      """
      AND ALP_EXCEPTION_DOUBLE flat
      AND ALP_EXCEPTION_DOUBLE unflat
      AND ALP_EXCEPTION_FLOAT flat
      AND ALP_EXCEPTION_FLOAT unflat
      AND ANY flat
      AND ANY unflat
      AND ARRAY flat
      AND ARRAY unflat
      AND BOOL flat
      AND BOOL unflat
      AND DOUBLE flat
      AND DOUBLE unflat
      AND FLOAT flat
      AND FLOAT unflat
      AND INT128 flat
      AND INT128 unflat
      AND INT16 flat
      AND INT16 unflat
      AND INT32 flat
      AND INT32 unflat
      AND INT64 flat
      AND INT64 unflat
      AND INT8 flat
      AND INT8 unflat
      AND INTERNAL_ID flat
      AND INTERNAL_ID unflat
      AND INTERVAL flat
      AND INTERVAL unflat
      AND JSON flat
      AND JSON unflat
      AND LIST flat
      AND LIST unflat
      AND POINTER flat
      AND POINTER unflat
      AND STRING flat
      AND STRING unflat
      AND STRUCT flat
      AND STRUCT unflat
      AND UINT128 flat
      AND UINT128 unflat
      AND UINT16 flat
      AND UINT16 unflat
      AND UINT32 flat
      AND UINT32 unflat
      AND UINT64 flat
      AND UINT64 unflat
      AND UINT8 flat
      AND UINT8 unflat
      CONTAINS ALP_EXCEPTION_DOUBLE flat
      CONTAINS ALP_EXCEPTION_DOUBLE unflat
      CONTAINS ALP_EXCEPTION_FLOAT flat
      CONTAINS ALP_EXCEPTION_FLOAT unflat
      CONTAINS ANY flat
      CONTAINS ANY unflat
      CONTAINS ARRAY flat
      CONTAINS ARRAY unflat
      CONTAINS BOOL flat
      CONTAINS BOOL unflat
      CONTAINS DOUBLE flat
      CONTAINS DOUBLE unflat
      CONTAINS FLOAT flat
      CONTAINS FLOAT unflat
      CONTAINS INT128 flat
      CONTAINS INT128 unflat
      CONTAINS INT16 flat
      CONTAINS INT16 unflat
      CONTAINS INT32 flat
      CONTAINS INT32 unflat
      CONTAINS INT64 flat
      CONTAINS INT64 unflat
      CONTAINS INT8 flat
      CONTAINS INT8 unflat
      CONTAINS INTERNAL_ID flat
      CONTAINS INTERNAL_ID unflat
      CONTAINS INTERVAL flat
      CONTAINS INTERVAL unflat
      CONTAINS JSON flat
      CONTAINS JSON unflat
      CONTAINS LIST flat
      CONTAINS LIST unflat
      CONTAINS POINTER flat
      CONTAINS POINTER unflat
      CONTAINS STRING flat
      CONTAINS STRING unflat
      CONTAINS STRUCT flat
      CONTAINS STRUCT unflat
      CONTAINS UINT128 flat
      CONTAINS UINT128 unflat
      CONTAINS UINT16 flat
      CONTAINS UINT16 unflat
      CONTAINS UINT32 flat
      CONTAINS UINT32 unflat
      CONTAINS UINT64 flat
      CONTAINS UINT64 unflat
      CONTAINS UINT8 flat
      CONTAINS UINT8 unflat
      EQUALS BOOL flat
      EQUALS BOOL unflat
      EQUALS INT32 flat
      EQUALS INT32 unflat
      EQUALS INT64 flat
      EQUALS INT64 unflat
      EQUALS INTERNAL_ID flat
      EQUALS INTERNAL_ID unflat
      EQUALS STRING flat
      EQUALS STRING unflat
      GREATER_THAN BOOL flat
      GREATER_THAN BOOL unflat
      GREATER_THAN INT32 flat
      GREATER_THAN INT32 unflat
      GREATER_THAN INT64 flat
      GREATER_THAN INT64 unflat
      GREATER_THAN INTERNAL_ID flat
      GREATER_THAN INTERNAL_ID unflat
      GREATER_THAN STRING flat
      GREATER_THAN STRING unflat
      GREATER_THAN_EQUALS BOOL flat
      GREATER_THAN_EQUALS BOOL unflat
      GREATER_THAN_EQUALS INT32 flat
      GREATER_THAN_EQUALS INT32 unflat
      GREATER_THAN_EQUALS INT64 flat
      GREATER_THAN_EQUALS INT64 unflat
      GREATER_THAN_EQUALS INTERNAL_ID flat
      GREATER_THAN_EQUALS INTERNAL_ID unflat
      GREATER_THAN_EQUALS STRING flat
      GREATER_THAN_EQUALS STRING unflat
      IS_NOT_NULL ALP_EXCEPTION_DOUBLE flat
      IS_NOT_NULL ALP_EXCEPTION_DOUBLE unflat
      IS_NOT_NULL ALP_EXCEPTION_FLOAT flat
      IS_NOT_NULL ALP_EXCEPTION_FLOAT unflat
      IS_NOT_NULL ANY flat
      IS_NOT_NULL ANY unflat
      IS_NOT_NULL ARRAY flat
      IS_NOT_NULL ARRAY unflat
      IS_NOT_NULL BOOL flat
      IS_NOT_NULL BOOL unflat
      IS_NOT_NULL DOUBLE flat
      IS_NOT_NULL DOUBLE unflat
      IS_NOT_NULL FLOAT flat
      IS_NOT_NULL FLOAT unflat
      IS_NOT_NULL INT128 flat
      IS_NOT_NULL INT128 unflat
      IS_NOT_NULL INT16 flat
      IS_NOT_NULL INT16 unflat
      IS_NOT_NULL INT32 flat
      IS_NOT_NULL INT32 unflat
      IS_NOT_NULL INT64 flat
      IS_NOT_NULL INT64 unflat
      IS_NOT_NULL INT8 flat
      IS_NOT_NULL INT8 unflat
      IS_NOT_NULL INTERNAL_ID flat
      IS_NOT_NULL INTERNAL_ID unflat
      IS_NOT_NULL INTERVAL flat
      IS_NOT_NULL INTERVAL unflat
      IS_NOT_NULL JSON flat
      IS_NOT_NULL JSON unflat
      IS_NOT_NULL LIST flat
      IS_NOT_NULL LIST unflat
      IS_NOT_NULL POINTER flat
      IS_NOT_NULL POINTER unflat
      IS_NOT_NULL STRING flat
      IS_NOT_NULL STRING unflat
      IS_NOT_NULL STRUCT flat
      IS_NOT_NULL STRUCT unflat
      IS_NOT_NULL UINT128 flat
      IS_NOT_NULL UINT128 unflat
      IS_NOT_NULL UINT16 flat
      IS_NOT_NULL UINT16 unflat
      IS_NOT_NULL UINT32 flat
      IS_NOT_NULL UINT32 unflat
      IS_NOT_NULL UINT64 flat
      IS_NOT_NULL UINT64 unflat
      IS_NOT_NULL UINT8 flat
      IS_NOT_NULL UINT8 unflat
      LESS_THAN BOOL flat
      LESS_THAN BOOL unflat
      LESS_THAN INT32 flat
      LESS_THAN INT32 unflat
      LESS_THAN INT64 flat
      LESS_THAN INT64 unflat
      LESS_THAN INTERNAL_ID flat
      LESS_THAN INTERNAL_ID unflat
      LESS_THAN STRING flat
      LESS_THAN STRING unflat
      LESS_THAN_EQUALS BOOL flat
      LESS_THAN_EQUALS BOOL unflat
      LESS_THAN_EQUALS INT32 flat
      LESS_THAN_EQUALS INT32 unflat
      LESS_THAN_EQUALS INT64 flat
      LESS_THAN_EQUALS INT64 unflat
      LESS_THAN_EQUALS INTERNAL_ID flat
      LESS_THAN_EQUALS INTERNAL_ID unflat
      LESS_THAN_EQUALS STRING flat
      LESS_THAN_EQUALS STRING unflat
      NOT_EQUALS BOOL flat
      NOT_EQUALS BOOL unflat
      NOT_EQUALS INT32 flat
      NOT_EQUALS INT32 unflat
      NOT_EQUALS INT64 flat
      NOT_EQUALS INT64 unflat
      NOT_EQUALS INTERNAL_ID flat
      NOT_EQUALS INTERNAL_ID unflat
      NOT_EQUALS STRING flat
      NOT_EQUALS STRING unflat
      TO_DATE ALP_EXCEPTION_DOUBLE flat
      TO_DATE ALP_EXCEPTION_DOUBLE unflat
      TO_DATE ALP_EXCEPTION_FLOAT flat
      TO_DATE ALP_EXCEPTION_FLOAT unflat
      TO_DATE ANY flat
      TO_DATE ANY unflat
      TO_DATE ARRAY flat
      TO_DATE ARRAY unflat
      TO_DATE BOOL flat
      TO_DATE BOOL unflat
      TO_DATE DOUBLE flat
      TO_DATE DOUBLE unflat
      TO_DATE FLOAT flat
      TO_DATE FLOAT unflat
      TO_DATE INT128 flat
      TO_DATE INT128 unflat
      TO_DATE INT16 flat
      TO_DATE INT16 unflat
      TO_DATE INT32 flat
      TO_DATE INT32 unflat
      TO_DATE INT64 flat
      TO_DATE INT64 unflat
      TO_DATE INT8 flat
      TO_DATE INT8 unflat
      TO_DATE INTERNAL_ID flat
      TO_DATE INTERNAL_ID unflat
      TO_DATE INTERVAL flat
      TO_DATE INTERVAL unflat
      TO_DATE JSON flat
      TO_DATE JSON unflat
      TO_DATE LIST flat
      TO_DATE LIST unflat
      TO_DATE POINTER flat
      TO_DATE POINTER unflat
      TO_DATE STRING flat
      TO_DATE STRING unflat
      TO_DATE STRUCT flat
      TO_DATE STRUCT unflat
      TO_DATE UINT128 flat
      TO_DATE UINT128 unflat
      TO_DATE UINT16 flat
      TO_DATE UINT16 unflat
      TO_DATE UINT32 flat
      TO_DATE UINT32 unflat
      TO_DATE UINT64 flat
      TO_DATE UINT64 unflat
      TO_DATE UINT8 flat
      TO_DATE UINT8 unflat
      """;

  /** Repository-relative production sources that reference {@code jdk.incubator.vector}, sorted. */
  private static final List<String> PINNED_VECTOR_API_SOURCES =
      List.of(
          "codegen/src/main/java/io/github/semyonsinchenko/ladybug4j/codegen/CodegenTemplates.java",
          "codegen/src/main/java/io/github/semyonsinchenko/ladybug4j/codegen/SpeciesPolicy.java",
          "codegen/src/main/java/io/github/semyonsinchenko/ladybug4j/codegen/StageCacheKey.java",
          "codegen/src/main/java/io/github/semyonsinchenko/ladybug4j/codegen/StageCompiler.java",
          "codegen/src/main/java/io/github/semyonsinchenko/ladybug4j/codegen/runtime/VectorOps.java",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/hash/VectorHashFunctions.java",
          "function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/string/AsciiVectorKernels.java",
          "main/src/main/java/io/github/semyonsinchenko/ladybug4j/main/MainContracts.java",
          "main/src/main/java/io/github/semyonsinchenko/ladybug4j/main/StartupValidator.java");

  @Test
  void classifierCoverageEqualsThePin() {
    // Every lane type with a species is supported, so species absence hides no coverage.
    SpeciesPolicy allLanes = SpeciesPolicy.of(512);
    SortedSet<String> actual = new TreeSet<>();
    for (ScalarImplementation implementation : ScalarImplementation.values()) {
      for (PhysicalTypeId type : PhysicalTypeId.values()) {
        for (boolean flat : new boolean[] {true, false}) {
          StageIR ir = oneCall(implementation, type, flat);
          NodeClass nodeClass =
              Capabilities.classify(ir, ir.nodes().getLast(), allLanes).nodeClass();
          if (nodeClass != NodeClass.UNSUPPORTED) {
            actual.add(implementation + " " + type + (flat ? " flat" : " unflat"));
          }
        }
      }
    }
    assertPinned(new TreeSet<>(PINNED_COVERAGE.lines().toList()), actual, "classifier coverage");
  }

  @Test
  void vectorApiSourcesEqualThePin() throws IOException {
    String property = System.getProperty("ladybug4j.scanSourceRoots");
    assertNotNull(property, "ladybug4j.scanSourceRoots is not set by codegen/build.gradle.kts");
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
    assertPinned(new TreeSet<>(PINNED_VECTOR_API_SOURCES), actual, "Vector API source list");
  }

  private static void assertPinned(
      SortedSet<String> pinned, SortedSet<String> actual, String what) {
    SortedSet<String> added = new TreeSet<>(actual);
    added.removeAll(pinned);
    SortedSet<String> removed = new TreeSet<>(pinned);
    removed.removeAll(actual);
    assertTrue(
        added.isEmpty() && removed.isEmpty(),
        what + " differs from the pin: added " + added + ", removed " + removed + "; " + FREEZE);
  }

  /** {@code implementation} over two columns of {@code type}, both flat or both unflat. */
  private static StageIR oneCall(
      ScalarImplementation implementation, PhysicalTypeId type, boolean flat) {
    int domain = flat ? StageIR.FLAT : 0;
    StageIR.Encoding encoding = flat ? StageIR.Encoding.FLAT : StageIR.Encoding.PLAIN;
    List<StageIR.Column> columns = new ArrayList<>();
    List<StageIR.Node> nodes = new ArrayList<>();
    for (int i = 0; i < 2; i++) {
      columns.add(
          new StageIR.Column(new DataPos(0, i), LogicalTypeId.ANY, type, true, encoding, domain));
      nodes.add(
          new StageIR.Node(
              i,
              StageIR.Op.COLUMN,
              List.of(),
              null,
              -1,
              i,
              LogicalTypeId.ANY,
              type,
              true,
              encoding,
              domain,
              ErrorBehavior.NEVER,
              SideEffect.NONE,
              TestRegions.source("x"),
              0,
              -1));
    }
    KernelDescriptor kernel =
        new KernelDescriptor(
            implementation,
            List.of(type, type),
            PhysicalTypeId.BOOL,
            NullRule.PROPAGATE,
            ErrorBehavior.NEVER,
            SideEffect.NONE,
            VectorCapability.SCALAR_ONLY,
            1,
            1,
            1,
            "pin");
    nodes.add(
        new StageIR.Node(
            2,
            StageIR.Op.CALL,
            List.of(0, 1),
            kernel,
            -1,
            -1,
            LogicalTypeId.BOOL,
            PhysicalTypeId.BOOL,
            true,
            encoding,
            domain,
            ErrorBehavior.NEVER,
            SideEffect.NONE,
            TestRegions.source("f"),
            0,
            -1));
    return new StageIR(
        new ExpressionStageRegion(List.of(), List.of(), List.of(), List.of(), Set.of()),
        columns,
        nodes,
        List.of(),
        List.of(),
        List.of());
  }
}
