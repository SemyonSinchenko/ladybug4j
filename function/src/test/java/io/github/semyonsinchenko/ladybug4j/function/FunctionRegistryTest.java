package io.github.semyonsinchenko.ladybug4j.function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.LogicalTypeUtils;
import io.github.semyonsinchenko.ladybug4j.function.model.Determinism;
import io.github.semyonsinchenko.ladybug4j.function.model.ErrorBehavior;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionKind;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.model.NullRule;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.model.SideEffect;
import io.github.semyonsinchenko.ladybug4j.function.model.VectorCapability;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Built-in registry lookup, metadata, native names, and placeholders. */
class FunctionRegistryTest {

  private static final List<LogicalTypeId> TIMESTAMPS =
      List.of(
          LogicalTypeId.TIMESTAMP,
          LogicalTypeId.TIMESTAMP_SEC,
          LogicalTypeId.TIMESTAMP_MS,
          LogicalTypeId.TIMESTAMP_NS,
          LogicalTypeId.TIMESTAMP_TZ);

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
            "ABS",
            "ACOS",
            "ALL",
            "AND",
            "ANY",
            "ARRAY_APPEND",
            "ARRAY_CAT",
            "ARRAY_CONCAT",
            "ARRAY_CONTAINS",
            "ARRAY_EXTRACT",
            "ARRAY_HAS",
            "ARRAY_INDEXOF",
            "ARRAY_POSITION",
            "ARRAY_PREPEND",
            "ARRAY_PUSH_BACK",
            "ARRAY_PUSH_FRONT",
            "ARRAY_SLICE",
            "ARRAY_VALUE",
            "ASIN",
            "ATAN",
            "ATAN2",
            "AVG",
            "BITSHIFT_LEFT",
            "BITSHIFT_RIGHT",
            "BITWISE_AND",
            "BITWISE_OR",
            "BITWISE_XOR",
            "BLOB",
            "CARDINALITY",
            "CAST",
            "CBRT",
            "CEIL",
            "CEILING",
            "COLLECT",
            "CONCAT",
            "CONCAT_WS",
            "CONTAINS",
            "COS",
            "COST",
            "COT",
            "COUNT",
            "COUNT_STAR",
            "DATE",
            "DECODE",
            "DEGREES",
            "DURATION",
            "ELEMENT_AT",
            "ENCODE",
            "ENDS_WITH",
            "EQUALS",
            "EVEN",
            "FACTORIAL",
            "FLOOR",
            "GAMMA",
            "GREATER_THAN",
            "GREATER_THAN_EQUALS",
            "INITCAP",
            "INTERVAL",
            "IS_ACYCLIC",
            "IS_NOT_NULL",
            "IS_NULL",
            "IS_TRAIL",
            "LCASE",
            "LEFT",
            "LENGTH",
            "LESS_THAN",
            "LESS_THAN_EQUALS",
            "LEVENSHTEIN",
            "LGAMMA",
            "LIST_ANY_VALUE",
            "LIST_APPEND",
            "LIST_CAT",
            "LIST_CONCAT",
            "LIST_CONTAINS",
            "LIST_CREATION",
            "LIST_DISTINCT",
            "LIST_ELEMENT",
            "LIST_EXTRACT",
            "LIST_FILTER",
            "LIST_HAS",
            "LIST_HAS_ALL",
            "LIST_HAS_ANY",
            "LIST_INDEXOF",
            "LIST_MAX",
            "LIST_MIN",
            "LIST_POSITION",
            "LIST_PREPEND",
            "LIST_PRODUCT",
            "LIST_REDUCE",
            "LIST_REVERSE",
            "LIST_REVERSE_SORT",
            "LIST_SLICE",
            "LIST_SORT",
            "LIST_SUM",
            "LIST_TO_STRING",
            "LIST_TRANSFORM",
            "LIST_UNIQUE",
            "LN",
            "LOG",
            "LOG10",
            "LOG2",
            "LOWER",
            "LPAD",
            "LTRIM",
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
            "OCTET_LENGTH",
            "OFFSET",
            "OR",
            "PI",
            "POW",
            "PREFIX",
            "PROPERTIES",
            "RADIANS",
            "RANGE",
            "REGEXP_EXTRACT",
            "REGEXP_EXTRACT_ALL",
            "REGEXP_FULL_MATCH",
            "REGEXP_MATCHES",
            "REGEXP_REPLACE",
            "REGEXP_SPLIT_TO_ARRAY",
            "RELATIONSHIPS",
            "RELS",
            "REPEAT",
            "REPLACE",
            "REVERSE",
            "RIGHT",
            "ROUND",
            "RPAD",
            "RTRIM",
            "SIGN",
            "SIN",
            "SINGLE",
            "SIZE",
            "SPLIT_PART",
            "SQRT",
            "STARTS_WITH",
            "STRING_SPLIT",
            "STRING_TO_ARRAY",
            "STRUCT_EXTRACT",
            "STRUCT_PACK",
            "STR_SPLIT",
            "SUBSTR",
            "SUBSTRING",
            "SUFFIX",
            "SUM",
            "TAN",
            "TIMESTAMP",
            "TOLOWER",
            "TOUPPER",
            "TO_BLOB",
            "TO_BOOL",
            "TO_DATE",
            "TO_DOUBLE",
            "TO_FLOAT",
            "TO_INT128",
            "TO_INT16",
            "TO_INT32",
            "TO_INT64",
            "TO_INT8",
            "TO_INTERVAL",
            "TO_SERIAL",
            "TO_UINT128",
            "TO_UINT16",
            "TO_UINT32",
            "TO_UINT64",
            "TO_UINT8",
            "TO_UUID",
            "TRIM",
            "UCASE",
            "UNION_EXTRACT",
            "UNION_TAG",
            "UNION_VALUE",
            "UPPER",
            "UUID",
            "XOR",
            "^"),
        // The underscore names are internal kernels, which no query can call.
        registry.descriptors().stream()
            .map(FunctionDescriptor::name)
            .filter(name -> !name.startsWith("_"))
            .toList());
    assertEquals(Optional.empty(), registry.nativeEntryKind("_TEMPORAL_PART"));
    assertEquals(registry.lookup("contains"), registry.lookup("CONTAINS"));
    assertEquals(registry.lookup("Count_Star"), registry.lookup("COUNT_STAR"));
    assertEquals(registry.lookup("collect"), registry.lookup("COLLECT"));
    assertTrue(registry.lookup("COLLECT").isPresent());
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
            "ladybug4j-functions-v0.22.1-change365",
            "eda809e7a7be5395c9a72ecdddc82b762e03ec25aedd5837ccd52e6ae1bb5b0a"),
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
    // Every native type, then COUNT over DECIMAL beyond native.
    assertEquals(2 * LogicalTypeUtils.ALL_VALID.size() + 2, count.overloads().size());
    assertEquals("(DECIMAL) -> INT64", count.overloads().getLast().signature());
    assertTrue(count.matchAggregate(List.of(LogicalTypeId.DECIMAL), true).isImplemented());
    FunctionOverload distinctInt64 = count.matchAggregate(List.of(LogicalTypeId.INT64), true);
    assertTrue(distinctInt64.distinct());
    assertEquals(ScalarImplementation.COUNT, distinctInt64.scalarImplementation());
    assertEquals(NullRule.IGNORE_NULLS, distinctInt64.nullRule());
    // UUID is a QUERY type.
    assertTrue(count.matchAggregate(List.of(LogicalTypeId.UUID), false).isImplemented());
    FunctionOverload star =
        registry.lookup("COUNT_STAR").orElseThrow().matchAggregate(List.of(), false);
    assertEquals(LogicalTypeId.INT64, star.returnType());
    assertEquals("() -> INT64", star.signature());
  }

  /**
   * Native {@code appendSumOrAvgFuncs} and {@code getMinMaxFunction} order and result types; only
   * the proposal's argument types are implemented.
   */
  @Test
  void sumAvgMinMaxRegisterEveryNativeOverloadAndImplementTheProposalTypes() {
    FunctionDescriptor sum = registry.lookup("SUM").orElseThrow();
    assertEquals(FunctionKind.AGGREGATE, sum.kind());
    // Native's 26, then the decimal pair beyond native, last.
    assertEquals(28, sum.overloads().size());
    assertEquals("(INT128) -> INT128", sum.overloads().get(0).signature());
    assertEquals("(DECIMAL) -> DECIMAL", sum.overloads().get(27).signature());
    assertTrue(sum.matchAggregate(List.of(LogicalTypeId.DECIMAL), true).isImplemented());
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
    // SUM is implemented over every integer width; an unsigned one sums to UINT128.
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
      LogicalTypeId argument = overload.parameterTypes().getFirst();
      assertEquals(
          argument == LogicalTypeId.DECIMAL ? LogicalTypeId.DECIMAL : LogicalTypeId.DOUBLE,
          overload.returnType(),
          overload.toString());
      assertEquals(
          integers.contains(argument)
              || argument == LogicalTypeId.DOUBLE
              || argument == LogicalTypeId.FLOAT
              || argument == LogicalTypeId.DECIMAL,
          overload.isImplemented(),
          overload.toString());
    }
    for (String name : List.of("MIN", "MAX")) {
      FunctionDescriptor minOrMax = registry.lookup(name).orElseThrow();
      assertEquals(50, minOrMax.overloads().size());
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
                || TIMESTAMPS.contains(type)
                || type == LogicalTypeId.INTERVAL
                || type == LogicalTypeId.STRING
                || type == LogicalTypeId.DECIMAL
                // BLOB and UUID through the STRING and INT128 kernels.
                || type == LogicalTypeId.BLOB
                || type == LogicalTypeId.UUID,
            overload.isImplemented(),
            overload.toString());
        assertEquals(ErrorBehavior.NEVER, overload.errorBehavior());
      }
      assertThrows(
          FunctionMismatchException.class,
          () -> minOrMax.matchAggregate(List.of(LogicalTypeId.INTERNAL_ID), false));
    }
  }

  /**
   * The QUERY gate opens the same-type timestamp comparisons, MIN, MAX and COUNT with native's
   * result types; SUM and AVG have no timestamp overload; TIMESTAMP(STRING) is native's cast
   * function, folded at binding only; and the CAST table holds every cast among DATE and the
   * timestamp types, failing exactly where a multiplication can overflow.
   */
  @Test
  void timestampOverloadsHaveNativeResultTypes() {
    for (LogicalTypeId type : TIMESTAMPS) {
      for (String comparison :
          List.of(
              "EQUALS",
              "NOT_EQUALS",
              "LESS_THAN",
              "LESS_THAN_EQUALS",
              "GREATER_THAN",
              "GREATER_THAN_EQUALS")) {
        FunctionOverload overload =
            registry.lookup(comparison).orElseThrow().matchScalar(List.of(type, type));
        assertEquals(List.of(type, type), overload.parameterTypes());
        assertEquals(LogicalTypeId.BOOL, overload.returnType());
        assertTrue(overload.isImplemented(), overload.toString());
      }
      for (boolean distinct : new boolean[] {true, false}) {
        for (String name : List.of("MIN", "MAX")) {
          FunctionOverload overload =
              registry.lookup(name).orElseThrow().matchAggregate(List.of(type), distinct);
          assertEquals(type, overload.returnType());
          assertTrue(overload.isImplemented(), overload.toString());
        }
        FunctionOverload count =
            registry.lookup("COUNT").orElseThrow().matchAggregate(List.of(type), distinct);
        assertEquals(LogicalTypeId.INT64, count.returnType());
        assertTrue(count.isImplemented(), count.toString());
        for (String name : List.of("SUM", "AVG")) {
          FunctionDescriptor function = registry.lookup(name).orElseThrow();
          assertThrows(
              FunctionMismatchException.class,
              () -> function.matchAggregate(List.of(type), distinct),
              name);
        }
      }
    }
    FunctionDescriptor timestamp = registry.lookup("timestamp").orElseThrow();
    assertEquals(1, timestamp.overloads().size());
    assertEquals("(STRING) -> TIMESTAMP", timestamp.overloads().getFirst().signature());
    assertFalse(timestamp.overloads().getFirst().isImplemented());
    List<LogicalTypeId> temporal = new ArrayList<>(TIMESTAMPS);
    temporal.addFirst(LogicalTypeId.DATE);
    for (LogicalTypeId source : temporal) {
      for (LogicalTypeId target : temporal) {
        Optional<FunctionOverload> cast = registry.integerCast(source, target);
        assertEquals(source != target, cast.isPresent(), source + " -> " + target);
        if (source == target) {
          continue;
        }
        FunctionOverload overload = cast.orElseThrow();
        assertEquals(target, overload.returnType());
        assertEquals(
            FunctionRegistry.temporalCastImplementation(target), overload.scalarImplementation());
        boolean multiplies =
            source == LogicalTypeId.DATE
                || source == LogicalTypeId.TIMESTAMP_SEC
                || source == LogicalTypeId.TIMESTAMP_MS
                || target == LogicalTypeId.TIMESTAMP_NS && source != LogicalTypeId.TIMESTAMP_NS;
        assertEquals(
            multiplies ? ErrorBehavior.OVERFLOW : ErrorBehavior.NEVER,
            overload.errorBehavior(),
            overload.toString());
      }
      // Native defines no cast between a temporal and a numeric type.
      assertEquals(Optional.empty(), registry.integerCast(source, LogicalTypeId.INT64));
      assertEquals(Optional.empty(), registry.integerCast(LogicalTypeId.INT64, source));
    }
  }

  @Test
  void comparisonsImplementOnlyTheBenchmarkTypes() {
    FunctionDescriptor equals = registry.lookup("EQUALS").orElseThrow();
    // One overload per type, the decimal overload, and the six exact comparisons between
    // mismatched exact types.
    assertEquals(LogicalTypeUtils.ALL_VALID.size() + 7, equals.overloads().size());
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
                  LogicalTypeId.TIMESTAMP,
                  LogicalTypeId.TIMESTAMP_SEC,
                  LogicalTypeId.TIMESTAMP_MS,
                  LogicalTypeId.TIMESTAMP_NS,
                  LogicalTypeId.TIMESTAMP_TZ,
                  LogicalTypeId.INTERVAL,
                  LogicalTypeId.LIST,
                  LogicalTypeId.ARRAY,
                  LogicalTypeId.STRUCT,
                  LogicalTypeId.MAP,
                  LogicalTypeId.UNION,
                  LogicalTypeId.BLOB,
                  LogicalTypeId.UUID,
                  LogicalTypeId.JSON)
              .contains(type);
      assertEquals(benchmark, overload.isImplemented(), type.name());
      assertEquals(List.of(type, type), overload.parameterTypes());
    }
    FunctionOverload decimal = equals.overloads().get(LogicalTypeUtils.ALL_VALID.size());
    assertEquals(List.of(LogicalTypeId.DECIMAL, LogicalTypeId.DECIMAL), decimal.parameterTypes());
    List<List<LogicalTypeId>> exact = new ArrayList<>();
    for (FunctionOverload overload :
        equals
            .overloads()
            .subList(LogicalTypeUtils.ALL_VALID.size() + 1, equals.overloads().size())) {
      assertEquals(ScalarImplementation.EQUALS, overload.scalarImplementation());
      exact.add(overload.parameterTypes());
    }
    assertEquals(
        List.of(
            List.of(LogicalTypeId.INT128, LogicalTypeId.UINT128),
            List.of(LogicalTypeId.UINT128, LogicalTypeId.INT128),
            List.of(LogicalTypeId.DECIMAL, LogicalTypeId.INT128),
            List.of(LogicalTypeId.INT128, LogicalTypeId.DECIMAL),
            List.of(LogicalTypeId.DECIMAL, LogicalTypeId.UINT128),
            List.of(LogicalTypeId.UINT128, LogicalTypeId.DECIMAL)),
        exact);
    assertEquals(
        List.of(LogicalTypeId.INT128, LogicalTypeId.UINT128),
        registry
            .exactComparison("EQUALS", LogicalTypeId.INT128, LogicalTypeId.UINT128)
            .orElseThrow()
            .parameterTypes());
    assertTrue(
        registry.exactComparison("EQUALS", LogicalTypeId.INT64, LogicalTypeId.UINT128).isEmpty());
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
  void unimplementedTableFunctionsStayAPlaceholder() {
    UnsupportedFeatureException failure =
        assertThrows(
            UnsupportedFeatureException.class, () -> TableFunctions.reject("CURRENT_SETTING"));
    assertEquals("LBJ-function-table-functions", failure.diagnosticId());
    assertEquals(Optional.of("TABLE_FUNCTION_ENTRY"), registry.nativeEntryKind("show_tables"));
  }

  /**
   * RECURSIVE_REL is a QUERY row, but a path has no comparison and no COUNT input; the overloads
   * stay registered for native matching and messages.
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
