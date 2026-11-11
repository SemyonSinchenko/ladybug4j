package io.github.semyonsinchenko.ladybug4j.function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalTypeUtils;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Built-in registry lookup, metadata, native names, and placeholders (task 3.2). */
class FunctionRegistryTest {

  private final FunctionRegistry registry = FunctionRegistry.builtIn();

  @Test
  void registersTheBenchmarkSubsetByUpperCasedName() {
    assertEquals(
        List.of(
            "%",
            "*",
            "+",
            "-",
            "/",
            "ALL",
            "AND",
            "ANY",
            "ARRAY_APPEND",
            "ARRAY_CAT",
            "ARRAY_CONCAT",
            "ARRAY_CONTAINS",
            "ARRAY_HAS",
            "ARRAY_INDEXOF",
            "ARRAY_POSITION",
            "ARRAY_PREPEND",
            "ARRAY_PUSH_BACK",
            "ARRAY_PUSH_FRONT",
            "ARRAY_SLICE",
            "ARRAY_VALUE",
            "AVG",
            "CARDINALITY",
            "CAST",
            "CONTAINS",
            "COST",
            "COUNT",
            "COUNT_STAR",
            "DATE",
            "ELEMENT_AT",
            "EQUALS",
            "GREATER_THAN",
            "GREATER_THAN_EQUALS",
            "IS_ACYCLIC",
            "IS_NOT_NULL",
            "IS_NULL",
            "IS_TRAIL",
            "LENGTH",
            "LESS_THAN",
            "LESS_THAN_EQUALS",
            "LIST_APPEND",
            "LIST_CAT",
            "LIST_CONCAT",
            "LIST_CONTAINS",
            "LIST_CREATION",
            "LIST_ELEMENT",
            "LIST_EXTRACT",
            "LIST_FILTER",
            "LIST_HAS",
            "LIST_INDEXOF",
            "LIST_POSITION",
            "LIST_PREPEND",
            "LIST_REVERSE",
            "LIST_SLICE",
            "LIST_TRANSFORM",
            "MAP",
            "MAP_EXTRACT",
            "MAP_KEYS",
            "MAP_VALUES",
            "MAX",
            "MIN",
            "NEGATE",
            "NODES",
            "NONE",
            "NOT",
            "NOT_EQUALS",
            "OR",
            "PROPERTIES",
            "RANGE",
            "RELATIONSHIPS",
            "RELS",
            "SINGLE",
            "SIZE",
            "STRUCT_EXTRACT",
            "STRUCT_PACK",
            "SUM",
            "TO_DATE",
            "TO_DOUBLE",
            "TO_FLOAT",
            "TO_INT128",
            "TO_INT16",
            "TO_INT32",
            "TO_INT64",
            "TO_INT8",
            "TO_SERIAL",
            "TO_UINT128",
            "TO_UINT16",
            "TO_UINT32",
            "TO_UINT64",
            "TO_UINT8",
            "UNION_EXTRACT",
            "UNION_TAG",
            "UNION_VALUE",
            "^"),
        registry.descriptors().stream().map(FunctionDescriptor::name).toList());
    assertEquals(registry.lookup("contains"), registry.lookup("CONTAINS"));
    assertEquals(registry.lookup("Count_Star"), registry.lookup("COUNT_STAR"));
    assertEquals(Optional.empty(), registry.lookup("LOWER"));
    assertEquals(FunctionRegistry.VERSION, registry.version());
  }

  /**
   * The registry content {@link FunctionRegistry#VERSION} stands for. A change to any descriptor,
   * overload, metadata value, rewrite function set, or the native name list changes the
   * fingerprint; update both pinned values together, so stale bound statements are detected by
   * version.
   */
  @Test
  void versionIsBumpedWithEveryRegistryChange() throws IOException, NoSuchAlgorithmException {
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    for (FunctionDescriptor descriptor : registry.descriptors()) {
      digest.update(descriptor.toString().getBytes(StandardCharsets.UTF_8));
    }
    for (RewriteFunctionSet rewrite : registry.rewriteSets()) {
      digest.update(rewrite.toString().getBytes(StandardCharsets.UTF_8));
    }
    try (InputStream names =
        FunctionRegistry.class.getResourceAsStream("native-function-names-v0.22.1.txt")) {
      digest.update(names.readAllBytes());
    }
    String fingerprint = HexFormat.of().formatHex(digest.digest());
    assertEquals(
        List.of(
            "ladybug4j-functions-v0.22.1-change123",
            "08eafac1d282bcb0db162b0fd71ad8a58b77884326d74e88bb57906c7cadab44"),
        List.of(FunctionRegistry.VERSION, fingerprint),
        "the registry changed: bump FunctionRegistry.VERSION and pin the new fingerprint");
  }

  /**
   * Task 1.2: a NODE or REL row flipping to QUERY must not add a scalar comparison overload; the
   * binder rewrites a pattern operand to its internal ID, and COUNT keeps counting that ID.
   */
  @Test
  void graphValueRowsDoNotAddScalarComparisonOverloads() {
    for (String name :
        List.of(
            "EQUALS",
            "NOT_EQUALS",
            "LESS_THAN",
            "LESS_THAN_EQUALS",
            "GREATER_THAN",
            "GREATER_THAN_EQUALS")) {
      for (FunctionOverload overload : registry.lookup(name).orElseThrow().overloads()) {
        boolean graph =
            overload.parameterTypes().equals(List.of(LogicalTypeId.NODE, LogicalTypeId.NODE))
                || overload.parameterTypes().equals(List.of(LogicalTypeId.REL, LogicalTypeId.REL));
        if (graph) {
          assertFalse(overload.isImplemented(), name + " accepts a graph operand");
        }
      }
    }
    for (LogicalTypeId type : List.of(LogicalTypeId.NODE, LogicalTypeId.REL)) {
      assertTrue(
          registry.lookup("COUNT").orElseThrow().overloads().stream()
              .anyMatch(
                  overload ->
                      overload.parameterTypes().equals(List.of(type)) && overload.isImplemented()),
          "COUNT over " + type + " stays its internal-ID rewrite");
      for (String name : List.of("MIN", "MAX")) {
        assertFalse(
            registry.lookup(name).orElseThrow().overloads().stream()
                .anyMatch(overload -> overload.parameterTypes().equals(List.of(type))),
            name + " has no " + type + " overload");
      }
    }
  }

  @Test
  void containsOverloadCarriesItsMetadata() {
    FunctionOverload contains =
        registry
            .lookup("CONTAINS")
            .orElseThrow()
            .matchScalar(List.of(LogicalTypeId.STRING, LogicalTypeId.STRING));
    assertEquals(LogicalTypeId.BOOL, contains.returnType());
    assertEquals(NullRule.PROPAGATE, contains.nullRule());
    assertEquals(Determinism.DETERMINISTIC, contains.determinism());
    assertEquals(SideEffect.NONE, contains.sideEffect());
    assertEquals(ErrorBehavior.NEVER, contains.errorBehavior());
    assertEquals(ScalarImplementation.CONTAINS, contains.scalarImplementation());
    assertEquals(VectorCapability.BYTE_STRING_KERNEL, contains.vectorCapability());
    assertEquals(FunctionOverload.CODEGEN_ABI_VERSION, contains.codegenAbiVersion());
  }

  @Test
  void dateIsAnAliasOfToDate() {
    FunctionOverload date = registry.lookup("DATE").orElseThrow().overloads().get(0);
    assertEquals(registry.lookup("TO_DATE").orElseThrow().overloads().get(0), date);
    assertEquals("TO_DATE", date.name());
    assertEquals(ErrorBehavior.CONVERSION, date.errorBehavior());
    assertEquals(ScalarImplementation.TO_DATE, date.scalarImplementation());
  }

  @Test
  void countRegistersEveryNativeTypeTimesDistinct() {
    FunctionDescriptor count = registry.lookup("COUNT").orElseThrow();
    assertEquals(FunctionKind.AGGREGATE, count.kind());
    // Every native type, then COUNT over DECIMAL beyond native (change 123, I14).
    assertEquals(2 * LogicalTypeUtils.ALL_VALID.size() + 2, count.overloads().size());
    assertEquals("(DECIMAL) -> INT64", count.overloads().getLast().signature());
    assertTrue(count.matchAggregate(List.of(LogicalTypeId.DECIMAL), true).isImplemented());
    FunctionOverload distinctInt64 = count.matchAggregate(List.of(LogicalTypeId.INT64), true);
    assertTrue(distinctInt64.distinct());
    assertEquals(ScalarImplementation.COUNT, distinctInt64.scalarImplementation());
    assertEquals(NullRule.IGNORE_NULLS, distinctInt64.nullRule());
    assertFalse(count.matchAggregate(List.of(LogicalTypeId.TIMESTAMP), false).isImplemented());
    FunctionOverload star =
        registry.lookup("COUNT_STAR").orElseThrow().matchAggregate(List.of(), false);
    assertEquals(LogicalTypeId.INT64, star.returnType());
    assertEquals("() -> INT64", star.signature());
  }

  /**
   * Native {@code appendSumOrAvgFuncs} and {@code getMinMaxFunction} order and result types; only
   * the proposal's argument types are implemented (change 43 design D7).
   */
  @Test
  void sumAvgMinMaxRegisterEveryNativeOverloadAndImplementTheProposalTypes() {
    FunctionDescriptor sum = registry.lookup("SUM").orElseThrow();
    assertEquals(FunctionKind.AGGREGATE, sum.kind());
    assertEquals(26, sum.overloads().size());
    assertEquals("(INT128) -> INT128", sum.overloads().get(0).signature());
    assertTrue(sum.overloads().get(0).distinct());
    FunctionOverload sumInt64 = sum.matchAggregate(List.of(LogicalTypeId.INT64), false);
    assertEquals(LogicalTypeId.INT128, sumInt64.returnType());
    assertEquals(ScalarImplementation.SUM, sumInt64.scalarImplementation());
    assertEquals(ErrorBehavior.OVERFLOW, sumInt64.errorBehavior());
    assertEquals(
        LogicalTypeId.UINT128,
        sum.matchAggregate(List.of(LogicalTypeId.UINT8), false).returnType());
    assertEquals(
        LogicalTypeId.DOUBLE, sum.matchAggregate(List.of(LogicalTypeId.FLOAT), true).returnType());
    assertEquals(
        LogicalTypeId.INT128, sum.matchAggregate(List.of(LogicalTypeId.SERIAL), true).returnType());
    // Change 123: SUM is implemented over every integer width; an unsigned one sums to UINT128.
    assertTrue(sum.matchAggregate(List.of(LogicalTypeId.INT32), false).isImplemented());
    assertTrue(sum.matchAggregate(List.of(LogicalTypeId.SERIAL), false).isImplemented());
    assertTrue(sum.matchAggregate(List.of(LogicalTypeId.UINT8), false).isImplemented());
    assertEquals(
        LogicalTypeId.UINT128,
        sum.matchAggregate(List.of(LogicalTypeId.UINT128), false).returnType());
    assertTrue(sum.matchAggregate(List.of(LogicalTypeId.INT128), true).isImplemented());
    List<LogicalTypeId> integers =
        List.of(
            LogicalTypeId.INT128,
            LogicalTypeId.UINT128,
            LogicalTypeId.INT64,
            LogicalTypeId.INT32,
            LogicalTypeId.INT16,
            LogicalTypeId.INT8,
            LogicalTypeId.SERIAL,
            LogicalTypeId.UINT64,
            LogicalTypeId.UINT32,
            LogicalTypeId.UINT16,
            LogicalTypeId.UINT8);
    FunctionDescriptor avg = registry.lookup("AVG").orElseThrow();
    for (FunctionOverload overload : avg.overloads()) {
      assertEquals(LogicalTypeId.DOUBLE, overload.returnType(), overload.toString());
      LogicalTypeId argument = overload.parameterTypes().getFirst();
      assertEquals(
          integers.contains(argument)
              || argument == LogicalTypeId.DOUBLE
              || argument == LogicalTypeId.FLOAT,
          overload.isImplemented(),
          overload.toString());
    }
    for (String name : List.of("MIN", "MAX")) {
      FunctionDescriptor minOrMax = registry.lookup(name).orElseThrow();
      assertEquals(48, minOrMax.overloads().size());
      assertEquals("(BOOL) -> BOOL", minOrMax.overloads().get(0).signature());
      for (FunctionOverload overload : minOrMax.overloads()) {
        LogicalTypeId type = overload.parameterTypes().getFirst();
        assertEquals(type, overload.returnType());
        assertEquals(
            type == LogicalTypeId.BOOL
                || integers.contains(type)
                || type == LogicalTypeId.DOUBLE
                || type == LogicalTypeId.FLOAT
                || type == LogicalTypeId.DATE
                || type == LogicalTypeId.STRING,
            overload.isImplemented(),
            overload.toString());
        assertEquals(ErrorBehavior.NEVER, overload.errorBehavior());
      }
      assertThrows(
          FunctionMismatchException.class,
          () -> minOrMax.matchAggregate(List.of(LogicalTypeId.INTERNAL_ID), false));
    }
  }

  @Test
  void comparisonsImplementOnlyTheBenchmarkTypes() {
    FunctionDescriptor equals = registry.lookup("EQUALS").orElseThrow();
    assertEquals(LogicalTypeUtils.ALL_VALID.size() + 1, equals.overloads().size());
    for (int i = 0; i < LogicalTypeUtils.ALL_VALID.size(); i++) {
      LogicalTypeId type = LogicalTypeUtils.ALL_VALID.get(i);
      FunctionOverload overload = equals.overloads().get(i);
      boolean benchmark =
          List.of(
                  LogicalTypeId.INT128,
                  LogicalTypeId.UINT128,
                  LogicalTypeId.INTERNAL_ID,
                  LogicalTypeId.BOOL,
                  LogicalTypeId.INT64,
                  LogicalTypeId.INT32,
                  LogicalTypeId.INT16,
                  LogicalTypeId.INT8,
                  LogicalTypeId.SERIAL,
                  LogicalTypeId.UINT64,
                  LogicalTypeId.UINT32,
                  LogicalTypeId.UINT16,
                  LogicalTypeId.UINT8,
                  LogicalTypeId.DOUBLE,
                  LogicalTypeId.FLOAT,
                  LogicalTypeId.STRING,
                  LogicalTypeId.DATE,
                  LogicalTypeId.LIST,
                  LogicalTypeId.ARRAY,
                  LogicalTypeId.STRUCT,
                  LogicalTypeId.MAP,
                  LogicalTypeId.UNION)
              .contains(type);
      assertEquals(benchmark, overload.isImplemented(), type.name());
      assertEquals(List.of(type, type), overload.parameterTypes());
    }
    FunctionOverload decimal = equals.overloads().get(LogicalTypeUtils.ALL_VALID.size());
    assertEquals(List.of(LogicalTypeId.DECIMAL, LogicalTypeId.DECIMAL), decimal.parameterTypes());
    assertTrue(decimal.isImplemented());
    FunctionOverload and = registry.lookup("AND").orElseThrow().overloads().get(0);
    assertEquals(NullRule.THREE_VALUED_AND, and.nullRule());
    FunctionOverload isNotNull = registry.lookup("IS_NOT_NULL").orElseThrow().overloads().get(0);
    assertEquals(NullRule.NEVER_NULL_INPUT_SENSITIVE, isNotNull.nullRule());
    FunctionOverload not = registry.lookup("NOT").orElseThrow().overloads().get(0);
    assertEquals(NullRule.PROPAGATE, not.nullRule());
    assertEquals(List.of(LogicalTypeId.BOOL), not.parameterTypes());
    assertEquals(ScalarImplementation.NOT, not.scalarImplementation());
  }

  @Test
  void nativeNamesSeparateUnsupportedFromUnknown() {
    assertEquals(Optional.of("SCALAR_FUNCTION_ENTRY"), registry.nativeEntryKind("lower"));
    assertEquals(Optional.of("AGGREGATE_FUNCTION_ENTRY"), registry.nativeEntryKind("SUM"));
    assertEquals(Optional.of("TABLE_FUNCTION_ENTRY"), registry.nativeEntryKind("show_tables"));
    assertEquals(Optional.of("SCALAR_FUNCTION_ENTRY"), registry.nativeEntryKind("DATE"));
    assertEquals(Optional.empty(), registry.nativeEntryKind("DUMMY"));
    // Operators are expression types natively, not catalog functions.
    assertEquals(Optional.empty(), registry.nativeEntryKind("AND"));
    assertEquals(Optional.empty(), registry.nativeEntryKind("IS_NOT_NULL"));
    assertEquals(Optional.empty(), registry.nativeEntryKind("NOT"));
    UnsupportedFeatureException failure =
        assertThrows(UnsupportedFeatureException.class, () -> UnsupportedBuiltin.reject("LOWER"));
    assertEquals("LBJ-function-unsupported-builtin", failure.diagnosticId());
  }

  @Test
  void tableFunctionsStayAPlaceholder() {
    UnsupportedFeatureException failure =
        assertThrows(
            UnsupportedFeatureException.class, () -> registry.tableFunction("show_tables"));
    assertEquals("LBJ-function-table-functions", failure.diagnosticId());
  }

  /**
   * Change 114: RECURSIVE_REL is a QUERY row, but a path has no comparison and no COUNT input; the
   * overloads stay registered for native matching and messages.
   */
  @Test
  void pathComparisonsAndCountsStayUnimplemented() {
    FunctionRegistry registry = FunctionRegistry.builtIn();
    for (String comparison : List.of("EQUALS", "NOT_EQUALS", "LESS_THAN")) {
      FunctionOverload overload =
          registry
              .lookup(comparison)
              .orElseThrow()
              .matchScalar(List.of(LogicalTypeId.RECURSIVE_REL, LogicalTypeId.RECURSIVE_REL));
      assertFalse(overload.isImplemented(), comparison);
    }
    for (boolean distinct : new boolean[] {false, true}) {
      FunctionOverload count =
          registry
              .lookup("COUNT")
              .orElseThrow()
              .matchAggregate(List.of(LogicalTypeId.RECURSIVE_REL), distinct);
      assertFalse(count.isImplemented());
    }
    assertTrue(
        registry
            .lookup("COUNT")
            .orElseThrow()
            .matchAggregate(List.of(LogicalTypeId.NODE), false)
            .isImplemented(),
        "a pattern node still counts by its internal ID");
  }
}
