package io.github.semyonsinchenko.ladybug4j.function;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.TypeSupport;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.LogicalTypeUtils;
import io.github.semyonsinchenko.ladybug4j.function.model.Determinism;
import io.github.semyonsinchenko.ladybug4j.function.model.ErrorBehavior;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionImplementation;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionKind;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.model.NullRule;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.model.SideEffect;
import io.github.semyonsinchenko.ladybug4j.function.model.VectorCapability;
import io.github.semyonsinchenko.ladybug4j.function.spi.AggregateDefinition;
import io.github.semyonsinchenko.ladybug4j.function.spi.FunctionLibrary;
import io.github.semyonsinchenko.ladybug4j.function.spi.ScalarDefinition;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The immutable built-in function registry: the benchmark subset of Ladybug {@code v0.22.1}
 * functions and operators, plus the native catalog name list that separates a natively known but
 * unimplemented function from one that does not exist.
 *
 * <p>Registered descriptors: the six comparisons, {@code AND}, {@code OR}, {@code NOT}, {@code
 * IS_NULL}, {@code IS_NOT_NULL}, {@code CONTAINS}, {@code TO_DATE} and its alias {@code DATE},
 * {@code TIMESTAMP} (folded at binding only), the arithmetic operators {@code + - * / % ^} and
 * {@code NEGATE}, {@code COUNT}, {@code COUNT_STAR}, {@code SUM}, {@code AVG}, {@code MIN}, {@code
 * MAX}, the list and array functions, and the struct, map and union functions. Comparisons and
 * aggregates register every native overload in native order so matching and mismatch messages agree
 * with native; overloads over types outside the benchmark set carry {@link
 * ScalarImplementation#UNIMPLEMENTED}. {@code AND}, {@code OR}, {@code NOT}, {@code IS_NULL} and
 * {@code IS_NOT_NULL} are expression operators natively, not catalog functions, so they never
 * resolve by function-call name.
 *
 * <p>Registered rewrite function sets in native registration order: {@code ID} with {@code (NODE)},
 * {@code (REL)}, and {@code (STRUCT)}, then {@code LENGTH} with {@code (RECURSIVE_REL)}. Native
 * rewrite functions have no return type and no kernel, so a {@link RewriteFunctionSet} carries only
 * its parameter-type lists.
 *
 * <p>Lifetime: immutable configuration built once ({@code IMMUTABLE_PLAN}); safe to share.
 */
public final class FunctionRegistry {

  /** The parameter pairs of the exact comparisons between mismatched exact types. */
  private static final List<List<LogicalTypeId>> EXACT_COMPARISON_PAIRS =
      List.of(
          List.of(LogicalTypeId.INT128, LogicalTypeId.UINT128),
          List.of(LogicalTypeId.UINT128, LogicalTypeId.INT128),
          List.of(LogicalTypeId.DECIMAL, LogicalTypeId.INT128),
          List.of(LogicalTypeId.INT128, LogicalTypeId.DECIMAL),
          List.of(LogicalTypeId.DECIMAL, LogicalTypeId.UINT128),
          List.of(LogicalTypeId.UINT128, LogicalTypeId.DECIMAL));

  /**
   * Bumped by any change to registered descriptors, overloads, rewrite function sets, metadata, or
   * the native name list; {@code FunctionRegistryTest} pins it next to a fingerprint of that
   * content.
   */
  public static final String VERSION =
      "ladybug4j-functions-" + NativeFormat.NATIVE_TAG + "-change365";

  /**
   * The internal {@code LABEL} overload over {@code (_ID, labels)}. It is not in the name-lookup
   * table: {@code label(n)} and {@code labels(n)} are the {@code LABEL}/{@code LABELS} rewrite
   * sets, whose binder reaches it through a pattern's {@code _LABEL} expression.
   */
  public static final FunctionOverload LABEL =
      scalar(
          "LABEL",
          List.of(LogicalTypeId.INTERNAL_ID, LogicalTypeId.LIST),
          LogicalTypeId.STRING,
          NullRule.PROPAGATE,
          ErrorBehavior.RUNTIME,
          ScalarImplementation.LABEL,
          VectorCapability.STRUCTURAL);

  /**
   * The internal node/rel pattern assembly overload over the value's field operands in field order.
   * Like {@link #LABEL} it is not in the name-lookup table; only the node/rel pattern evaluator's
   * description reaches it. Its declared result is {@code NODE}; a relationship description carries
   * the complete {@code REL} type itself.
   */
  public static final FunctionOverload PATTERN_PACK =
      scalar(
          "PATTERN_PACK",
          List.of(LogicalTypeId.ANY),
          LogicalTypeId.NODE,
          NullRule.NEVER_NULL,
          ErrorBehavior.NEVER,
          ScalarImplementation.PATTERN_PACK,
          VectorCapability.STRUCTURAL);

  /**
   * The internal one-argument {@code PROPERTIES} overload over {@code (nullness, field...)}. It is
   * not in the name-lookup table: the binder matches {@code properties(x)} against the registered
   * {@code (NODE)}, {@code (REL)} and {@code (STRUCT)} overloads, then builds the call over this
   * one with the complete {@code STRUCT} type.
   */
  public static final FunctionOverload PROPERTIES_PACK =
      scalar(
          "PROPERTIES",
          List.of(LogicalTypeId.ANY),
          LogicalTypeId.STRUCT,
          NullRule.NEVER_NULL,
          ErrorBehavior.NEVER,
          ScalarImplementation.PROPERTIES_PACK,
          VectorCapability.STRUCTURAL);

  /**
   * The internal path assembly overload over the path's segment operands in pattern order: node
   * values, relationship values and recursive relationship values. Like {@link #PATTERN_PACK} it is
   * not in the name-lookup table; only the path evaluator's description reaches it, carrying the
   * complete {@code RECURSIVE_REL} type itself.
   */
  public static final FunctionOverload PATH_PACK =
      scalar(
          "PATH_PACK",
          List.of(LogicalTypeId.ANY),
          LogicalTypeId.RECURSIVE_REL,
          NullRule.NEVER_NULL,
          ErrorBehavior.NEVER,
          ScalarImplementation.PATH_PACK,
          VectorCapability.STRUCTURAL);

  private static final String NATIVE_NAMES =
      "native-function-names-" + NativeFormat.NATIVE_TAG + ".txt";

  /** Native {@code LogicalTypeUtils::getNumericalLogicalTypeIDs} order. */
  private static final List<LogicalTypeId> NUMERICAL =
      List.of(
          LogicalTypeId.INT128,
          LogicalTypeId.INT64,
          LogicalTypeId.INT32,
          LogicalTypeId.INT16,
          LogicalTypeId.INT8,
          LogicalTypeId.SERIAL,
          LogicalTypeId.UINT128,
          LogicalTypeId.UINT64,
          LogicalTypeId.UINT32,
          LogicalTypeId.UINT16,
          LogicalTypeId.UINT8,
          LogicalTypeId.DOUBLE,
          LogicalTypeId.FLOAT);

  /** Native {@code LogicalTypeUtils::getIntegerTypeIDs} order. */
  private static final List<LogicalTypeId> INTEGER =
      List.of(
          LogicalTypeId.INT128,
          LogicalTypeId.INT64,
          LogicalTypeId.INT32,
          LogicalTypeId.INT16,
          LogicalTypeId.INT8,
          LogicalTypeId.SERIAL,
          LogicalTypeId.UINT128,
          LogicalTypeId.UINT64,
          LogicalTypeId.UINT32,
          LogicalTypeId.UINT16,
          LogicalTypeId.UINT8);

  /**
   * The integer types with 64-bit-or-narrower kernels: every width from {@code INT8} to {@code
   * UINT64}, and {@code SERIAL}, whose kernels are the {@code INT64} ones. The 128-bit types have
   * their own word-pair kernels ({@link #WIDE_INTEGERS}).
   */
  static final List<LogicalTypeId> KERNEL_INTEGERS =
      List.of(
          LogicalTypeId.INT64,
          LogicalTypeId.INT32,
          LogicalTypeId.INT16,
          LogicalTypeId.INT8,
          LogicalTypeId.SERIAL,
          LogicalTypeId.UINT64,
          LogicalTypeId.UINT32,
          LogicalTypeId.UINT16,
          LogicalTypeId.UINT8);

  /** {@code INT128} and {@code UINT128}, whose kernels work on two 64-bit words. */
  private static final List<LogicalTypeId> WIDE_INTEGERS =
      List.of(LogicalTypeId.INT128, LogicalTypeId.UINT128);

  /** Native's cast functions to numeric types, in {@code vector_cast_functions.cpp} order. */
  private static final List<Map.Entry<String, LogicalTypeId>> NUMERIC_CAST_FUNCTIONS =
      List.of(
          Map.entry("TO_SERIAL", LogicalTypeId.SERIAL),
          Map.entry("TO_INT64", LogicalTypeId.INT64),
          Map.entry("TO_INT32", LogicalTypeId.INT32),
          Map.entry("TO_INT16", LogicalTypeId.INT16),
          Map.entry("TO_INT8", LogicalTypeId.INT8),
          Map.entry("TO_UINT64", LogicalTypeId.UINT64),
          Map.entry("TO_UINT32", LogicalTypeId.UINT32),
          Map.entry("TO_UINT16", LogicalTypeId.UINT16),
          Map.entry("TO_UINT8", LogicalTypeId.UINT8),
          // The floating targets, implemented over the same source types.
          Map.entry("TO_DOUBLE", LogicalTypeId.DOUBLE),
          Map.entry("TO_FLOAT", LogicalTypeId.FLOAT),
          // The 128-bit targets. Native defines no TO_DECIMAL.
          Map.entry("TO_INT128", LogicalTypeId.INT128),
          Map.entry("TO_UINT128", LogicalTypeId.UINT128));

  /** {@code DATE} and the timestamp types, among which every cast is defined. */
  private static final List<LogicalTypeId> TEMPORAL =
      List.of(
          LogicalTypeId.DATE,
          LogicalTypeId.TIMESTAMP,
          LogicalTypeId.TIMESTAMP_SEC,
          LogicalTypeId.TIMESTAMP_MS,
          LogicalTypeId.TIMESTAMP_NS,
          LogicalTypeId.TIMESTAMP_TZ);

  private static final List<LogicalTypeId> UNSIGNED =
      List.of(
          LogicalTypeId.UINT128,
          LogicalTypeId.UINT64,
          LogicalTypeId.UINT32,
          LogicalTypeId.UINT16,
          LogicalTypeId.UINT8);

  /** Native {@code LogicalTypeUtils::getAllValidComparableLogicalTypes} order. */
  private static final List<LogicalTypeId> COMPARABLE =
      List.of(
          LogicalTypeId.BOOL,
          LogicalTypeId.INT64,
          LogicalTypeId.INT32,
          LogicalTypeId.INT16,
          LogicalTypeId.INT8,
          LogicalTypeId.UINT64,
          LogicalTypeId.UINT32,
          LogicalTypeId.UINT16,
          LogicalTypeId.UINT8,
          LogicalTypeId.INT128,
          LogicalTypeId.UINT128,
          LogicalTypeId.DOUBLE,
          LogicalTypeId.FLOAT,
          LogicalTypeId.DATE,
          LogicalTypeId.TIMESTAMP,
          LogicalTypeId.TIMESTAMP_NS,
          LogicalTypeId.TIMESTAMP_MS,
          LogicalTypeId.TIMESTAMP_SEC,
          LogicalTypeId.TIMESTAMP_TZ,
          LogicalTypeId.INTERVAL,
          LogicalTypeId.BLOB,
          LogicalTypeId.UUID,
          LogicalTypeId.STRING,
          LogicalTypeId.SERIAL);

  private final List<FunctionLibrary> libraries;
  private final Map<String, FunctionDescriptor> descriptors;
  private final Map<String, RewriteFunctionSet> rewriteSets;
  private final Map<String, String> nativeEntryKinds;

  private FunctionRegistry(
      List<FunctionLibrary> libraries,
      Map<String, FunctionDescriptor> descriptors,
      Map<String, RewriteFunctionSet> rewriteSets,
      Map<String, String> nativeEntryKinds) {
    this.libraries = libraries;
    this.descriptors = descriptors;
    this.rewriteSets = rewriteSets;
    this.nativeEntryKinds = nativeEntryKinds;
  }

  /**
   * The built-in registry: the {@link BuiltInFunctions} library alone; every call builds an equal,
   * independent instance.
   */
  public static FunctionRegistry builtIn() {
    BuiltInTables tables = builtInTables();
    BuiltInFunctions library = new BuiltInFunctions(List.copyOf(tables.descriptors().values()));
    Map<String, FunctionDescriptor> descriptors = new LinkedHashMap<>();
    for (FunctionDescriptor descriptor : library.functions()) {
      register(descriptors, descriptor);
    }
    return new FunctionRegistry(
        List.of(library),
        Map.copyOf(descriptors),
        java.util.Collections.unmodifiableMap(new LinkedHashMap<>(tables.rewriteSets())),
        readNativeEntryKinds());
  }

  /**
   * This registry and then the plugin library {@code library}. Every function of a plugin library
   * is a scalar function whose overloads are {@link ScalarDefinition}s or an aggregate function
   * whose overloads are {@link AggregateDefinition}s; its name is neither registered nor a native
   * function name.
   *
   * @throws IllegalArgumentException naming the library and function otherwise, or when a library
   *     of the same name is registered
   */
  public FunctionRegistry with(FunctionLibrary library) {
    String libraryName = library.name();
    for (FunctionLibrary registered : libraries) {
      if (registered.name().equals(libraryName)) {
        throw new IllegalArgumentException(
            "function library '" + libraryName + "' is registered twice");
      }
    }
    Map<String, FunctionDescriptor> next = new LinkedHashMap<>(descriptors);
    for (FunctionDescriptor descriptor : library.functions()) {
      String where = "function library '" + libraryName + "', function " + descriptor.name();
      Class<? extends FunctionImplementation> definition =
          switch (descriptor.kind()) {
            case SCALAR -> ScalarDefinition.class;
            case AGGREGATE -> AggregateDefinition.class;
            case REWRITE, TABLE ->
                throw new IllegalArgumentException(
                    where + ": a plugin function must be scalar or aggregate");
          };
      for (FunctionOverload overload : descriptor.overloads()) {
        if (!definition.isInstance(overload.implementation())) {
          throw new IllegalArgumentException(
              where
                  + ": a plugin "
                  + descriptor.kind().name().toLowerCase(java.util.Locale.ROOT)
                  + " overload must be evaluated by a "
                  + definition.getSimpleName());
        }
      }
      if (next.containsKey(descriptor.name()) || nativeEntryKinds.containsKey(descriptor.name())) {
        throw new IllegalArgumentException(where + ": the name is already a function");
      }
      next.put(descriptor.name(), descriptor);
    }
    List<FunctionLibrary> nextLibraries = new java.util.ArrayList<>(libraries);
    nextLibraries.add(library);
    return new FunctionRegistry(
        List.copyOf(nextLibraries), Map.copyOf(next), rewriteSets, nativeEntryKinds);
  }

  /** The registered libraries, the built-in functions first. */
  public List<FunctionLibrary> libraries() {
    return libraries;
  }

  /** The built-in descriptors in registration order and the rewrite function sets. */
  private record BuiltInTables(
      Map<String, FunctionDescriptor> descriptors, Map<String, RewriteFunctionSet> rewriteSets) {}

  private static BuiltInTables builtInTables() {
    Map<String, FunctionDescriptor> descriptors = new LinkedHashMap<>();
    Map<String, RewriteFunctionSet> rewriteSets = new LinkedHashMap<>();
    comparison(descriptors, "EQUALS", ScalarImplementation.EQUALS);
    comparison(descriptors, "NOT_EQUALS", ScalarImplementation.NOT_EQUALS);
    comparison(descriptors, "GREATER_THAN", ScalarImplementation.GREATER_THAN);
    comparison(descriptors, "GREATER_THAN_EQUALS", ScalarImplementation.GREATER_THAN_EQUALS);
    comparison(descriptors, "LESS_THAN", ScalarImplementation.LESS_THAN);
    comparison(descriptors, "LESS_THAN_EQUALS", ScalarImplementation.LESS_THAN_EQUALS);
    register(
        descriptors,
        new FunctionDescriptor(
            "AND",
            FunctionKind.SCALAR,
            List.of(
                scalar(
                    "AND",
                    List.of(LogicalTypeId.BOOL, LogicalTypeId.BOOL),
                    LogicalTypeId.BOOL,
                    NullRule.THREE_VALUED_AND,
                    ErrorBehavior.NEVER,
                    ScalarImplementation.AND,
                    VectorCapability.PRIMITIVE_LANES))));
    register(
        descriptors,
        new FunctionDescriptor(
            "OR",
            FunctionKind.SCALAR,
            List.of(
                scalar(
                    "OR",
                    List.of(LogicalTypeId.BOOL, LogicalTypeId.BOOL),
                    LogicalTypeId.BOOL,
                    NullRule.THREE_VALUED_OR,
                    ErrorBehavior.NEVER,
                    ScalarImplementation.OR,
                    VectorCapability.PRIMITIVE_LANES))));
    register(
        descriptors,
        new FunctionDescriptor(
            "NOT",
            FunctionKind.SCALAR,
            List.of(
                scalar(
                    "NOT",
                    List.of(LogicalTypeId.BOOL),
                    LogicalTypeId.BOOL,
                    NullRule.PROPAGATE,
                    ErrorBehavior.NEVER,
                    ScalarImplementation.NOT,
                    VectorCapability.PRIMITIVE_LANES))));
    register(
        descriptors,
        new FunctionDescriptor(
            "IS_NOT_NULL",
            FunctionKind.SCALAR,
            List.of(
                scalar(
                    "IS_NOT_NULL",
                    List.of(LogicalTypeId.ANY),
                    LogicalTypeId.BOOL,
                    NullRule.NEVER_NULL_INPUT_SENSITIVE,
                    ErrorBehavior.NEVER,
                    ScalarImplementation.IS_NOT_NULL,
                    VectorCapability.PRIMITIVE_LANES))));
    register(
        descriptors,
        new FunctionDescriptor(
            "IS_NULL",
            FunctionKind.SCALAR,
            List.of(
                scalar(
                    "IS_NULL",
                    List.of(LogicalTypeId.ANY),
                    LogicalTypeId.BOOL,
                    NullRule.NEVER_NULL_INPUT_SENSITIVE,
                    ErrorBehavior.NEVER,
                    ScalarImplementation.IS_NULL,
                    VectorCapability.PRIMITIVE_LANES))));
    register(
        descriptors,
        new FunctionDescriptor(
            "CONTAINS",
            FunctionKind.SCALAR,
            List.of(
                scalar(
                    "CONTAINS",
                    List.of(LogicalTypeId.STRING, LogicalTypeId.STRING),
                    LogicalTypeId.BOOL,
                    NullRule.PROPAGATE,
                    ErrorBehavior.NEVER,
                    ScalarImplementation.CONTAINS,
                    VectorCapability.BYTE_STRING_KERNEL))));
    // Native string functions, each alias reusing its function set as native's
    // SCALAR_FUNCTION_ALIAS does.
    registerString(
        descriptors,
        List.of("STARTS_WITH", "PREFIX"),
        List.of(LogicalTypeId.STRING, LogicalTypeId.STRING),
        LogicalTypeId.BOOL,
        ErrorBehavior.NEVER,
        ScalarImplementation.STARTS_WITH,
        VectorCapability.BYTE_STRING_KERNEL);
    registerString(
        descriptors,
        List.of("ENDS_WITH", "SUFFIX"),
        List.of(LogicalTypeId.STRING, LogicalTypeId.STRING),
        LogicalTypeId.BOOL,
        ErrorBehavior.NEVER,
        ScalarImplementation.ENDS_WITH,
        VectorCapability.BYTE_STRING_KERNEL);
    registerString(
        descriptors,
        List.of("LOWER", "TOLOWER", "LCASE"),
        List.of(LogicalTypeId.STRING),
        LogicalTypeId.STRING,
        ErrorBehavior.RUNTIME,
        ScalarImplementation.LOWER,
        VectorCapability.STRUCTURAL);
    registerString(
        descriptors,
        List.of("UPPER", "TOUPPER", "UCASE"),
        List.of(LogicalTypeId.STRING),
        LogicalTypeId.STRING,
        ErrorBehavior.RUNTIME,
        ScalarImplementation.UPPER,
        VectorCapability.STRUCTURAL);
    registerString(
        descriptors,
        List.of("INITCAP"),
        List.of(LogicalTypeId.STRING),
        LogicalTypeId.STRING,
        ErrorBehavior.RUNTIME,
        ScalarImplementation.INITCAP,
        VectorCapability.STRUCTURAL);
    for (ScalarImplementation trim :
        List.of(
            ScalarImplementation.TRIM, ScalarImplementation.LTRIM, ScalarImplementation.RTRIM)) {
      registerString(
          descriptors,
          List.of(trim.name()),
          List.of(LogicalTypeId.STRING),
          LogicalTypeId.STRING,
          ErrorBehavior.NEVER,
          trim,
          VectorCapability.STRUCTURAL);
    }
    registerString(
        descriptors,
        List.of("REPEAT"),
        List.of(LogicalTypeId.STRING, LogicalTypeId.INT64),
        LogicalTypeId.STRING,
        ErrorBehavior.RUNTIME,
        ScalarImplementation.REPEAT,
        VectorCapability.STRUCTURAL);
    registerString(
        descriptors,
        List.of("REPLACE"),
        List.of(LogicalTypeId.STRING, LogicalTypeId.STRING, LogicalTypeId.STRING),
        LogicalTypeId.STRING,
        ErrorBehavior.NEVER,
        ScalarImplementation.REPLACE,
        VectorCapability.STRUCTURAL);
    for (ScalarImplementation pad : List.of(ScalarImplementation.LPAD, ScalarImplementation.RPAD)) {
      registerString(
          descriptors,
          List.of(pad.name()),
          List.of(LogicalTypeId.STRING, LogicalTypeId.INT64, LogicalTypeId.STRING),
          LogicalTypeId.STRING,
          ErrorBehavior.RUNTIME,
          pad,
          VectorCapability.STRUCTURAL);
    }
    registerString(
        descriptors,
        List.of("SUBSTR", "SUBSTRING"),
        List.of(LogicalTypeId.STRING, LogicalTypeId.INT64, LogicalTypeId.INT64),
        LogicalTypeId.STRING,
        ErrorBehavior.NEVER,
        ScalarImplementation.SUBSTRING,
        VectorCapability.STRUCTURAL);
    for (ScalarImplementation byCount :
        List.of(
            ScalarImplementation.LEFT,
            ScalarImplementation.RIGHT,
            ScalarImplementation.STRING_EXTRACT)) {
      registerString(
          descriptors,
          List.of(
              byCount == ScalarImplementation.STRING_EXTRACT ? "ARRAY_EXTRACT" : byCount.name()),
          List.of(LogicalTypeId.STRING, LogicalTypeId.INT64),
          LogicalTypeId.STRING,
          ErrorBehavior.NEVER,
          byCount,
          VectorCapability.STRUCTURAL);
    }
    registerString(
        descriptors,
        List.of("SPLIT_PART"),
        List.of(LogicalTypeId.STRING, LogicalTypeId.STRING, LogicalTypeId.INT64),
        LogicalTypeId.STRING,
        ErrorBehavior.NEVER,
        ScalarImplementation.SPLIT_PART,
        VectorCapability.STRUCTURAL);
    registerString(
        descriptors,
        List.of("REVERSE"),
        List.of(LogicalTypeId.STRING),
        LogicalTypeId.STRING,
        ErrorBehavior.NEVER,
        ScalarImplementation.REVERSE,
        VectorCapability.STRUCTURAL);
    // BLOB, UUID and JSON: native's constructors and functions, and the internal
    // kernels of their casts to and from STRING.
    registerTyped(
        descriptors,
        List.of("TO_BLOB", "BLOB"),
        LogicalTypeId.STRING,
        LogicalTypeId.BLOB,
        ErrorBehavior.RUNTIME,
        ScalarImplementation.TEXT_TO_BLOB);
    registerTyped(
        descriptors,
        List.of("TO_UUID", "UUID"),
        LogicalTypeId.STRING,
        LogicalTypeId.UUID,
        ErrorBehavior.RUNTIME,
        ScalarImplementation.TEXT_TO_UUID);
    registerTyped(
        descriptors,
        List.of("OCTET_LENGTH"),
        LogicalTypeId.BLOB,
        LogicalTypeId.INT64,
        ErrorBehavior.NEVER,
        ScalarImplementation.OCTET_LENGTH);
    registerTyped(
        descriptors,
        List.of("ENCODE"),
        LogicalTypeId.STRING,
        LogicalTypeId.BLOB,
        ErrorBehavior.NEVER,
        ScalarImplementation.COPY_TEXT);
    registerTyped(
        descriptors,
        List.of("DECODE"),
        LogicalTypeId.BLOB,
        LogicalTypeId.STRING,
        ErrorBehavior.RUNTIME,
        ScalarImplementation.DECODE);
    registerTyped(
        descriptors,
        List.of("_BLOB_TO_TEXT"),
        LogicalTypeId.BLOB,
        LogicalTypeId.STRING,
        ErrorBehavior.NEVER,
        ScalarImplementation.BLOB_TO_TEXT);
    registerTyped(
        descriptors,
        List.of("_UUID_TO_TEXT"),
        LogicalTypeId.UUID,
        LogicalTypeId.STRING,
        ErrorBehavior.NEVER,
        ScalarImplementation.UUID_TO_TEXT);
    List<List<LogicalTypeId>> integers = new ArrayList<>();
    for (LogicalTypeId integer :
        List.of(
            LogicalTypeId.INT8,
            LogicalTypeId.INT16,
            LogicalTypeId.INT32,
            LogicalTypeId.INT64,
            LogicalTypeId.SERIAL,
            LogicalTypeId.UINT8,
            LogicalTypeId.UINT16,
            LogicalTypeId.UINT32,
            LogicalTypeId.UINT64,
            LogicalTypeId.BOOL,
            LogicalTypeId.FLOAT,
            LogicalTypeId.DOUBLE,
            LogicalTypeId.INT128,
            LogicalTypeId.UINT128)) {
      integers.add(List.of(integer));
    }
    registerRegex(
        descriptors,
        "_CAST_TO_STRING",
        integers,
        LogicalTypeId.STRING,
        ErrorBehavior.NEVER,
        ScalarImplementation.CAST_TO_STRING);
    registerTyped(
        descriptors,
        List.of("_DECIMAL_TO_TEXT"),
        LogicalTypeId.DECIMAL,
        LogicalTypeId.STRING,
        ErrorBehavior.NEVER,
        ScalarImplementation.DECIMAL_TO_TEXT);
    registerTyped(
        descriptors,
        List.of("_DATE_TO_TEXT"),
        LogicalTypeId.DATE,
        LogicalTypeId.STRING,
        ErrorBehavior.NEVER,
        ScalarImplementation.DATE_TO_TEXT);
    registerTyped(
        descriptors,
        List.of("_TIMESTAMP_TO_TEXT"),
        LogicalTypeId.TIMESTAMP,
        LogicalTypeId.STRING,
        ErrorBehavior.NEVER,
        ScalarImplementation.TIMESTAMP_TO_TEXT);
    registerTyped(
        descriptors,
        List.of("_TIMESTAMP_TZ_TO_TEXT"),
        LogicalTypeId.TIMESTAMP_TZ,
        LogicalTypeId.STRING,
        ErrorBehavior.NEVER,
        ScalarImplementation.TIMESTAMP_TZ_TO_TEXT);
    registerTyped(
        descriptors,
        List.of("_TIMESTAMP_NS_TO_TEXT"),
        LogicalTypeId.TIMESTAMP_NS,
        LogicalTypeId.STRING,
        ErrorBehavior.NEVER,
        ScalarImplementation.TIMESTAMP_NS_TO_TEXT);
    registerTyped(
        descriptors,
        List.of("_TIMESTAMP_MS_TO_TEXT"),
        LogicalTypeId.TIMESTAMP_MS,
        LogicalTypeId.STRING,
        ErrorBehavior.NEVER,
        ScalarImplementation.TIMESTAMP_MS_TO_TEXT);
    registerTyped(
        descriptors,
        List.of("_TIMESTAMP_SEC_TO_TEXT"),
        LogicalTypeId.TIMESTAMP_SEC,
        LogicalTypeId.STRING,
        ErrorBehavior.NEVER,
        ScalarImplementation.TIMESTAMP_SEC_TO_TEXT);
    registerTyped(
        descriptors,
        List.of("_TEXT_TO_JSON"),
        LogicalTypeId.STRING,
        LogicalTypeId.JSON,
        ErrorBehavior.NEVER,
        ScalarImplementation.COPY_TEXT);
    registerTyped(
        descriptors,
        List.of("_JSON_TO_TEXT"),
        LogicalTypeId.JSON,
        LogicalTypeId.STRING,
        ErrorBehavior.NEVER,
        ScalarImplementation.COPY_TEXT);
    // The regex functions.
    LogicalTypeId text = LogicalTypeId.STRING;
    registerRegex(
        descriptors,
        "REGEXP_FULL_MATCH",
        List.of(List.of(text, text)),
        LogicalTypeId.BOOL,
        ErrorBehavior.NEVER,
        ScalarImplementation.REGEXP_FULL_MATCH);
    registerRegex(
        descriptors,
        "REGEXP_MATCHES",
        List.of(List.of(text, text)),
        LogicalTypeId.BOOL,
        ErrorBehavior.NEVER,
        ScalarImplementation.REGEXP_MATCHES);
    registerRegex(
        descriptors,
        "REGEXP_REPLACE",
        List.of(List.of(text, text, text, text), List.of(text, text, text)),
        text,
        ErrorBehavior.NEVER,
        ScalarImplementation.REGEXP_REPLACE);
    registerRegex(
        descriptors,
        "REGEXP_EXTRACT",
        List.of(List.of(text, text), List.of(text, text, LogicalTypeId.INT64)),
        text,
        ErrorBehavior.RUNTIME,
        ScalarImplementation.REGEXP_EXTRACT);
    registerRegex(
        descriptors,
        "REGEXP_EXTRACT_ALL",
        List.of(List.of(text, text), List.of(text, text, LogicalTypeId.INT64)),
        LogicalTypeId.LIST,
        ErrorBehavior.RUNTIME,
        ScalarImplementation.REGEXP_EXTRACT_ALL);
    registerRegex(
        descriptors,
        "REGEXP_SPLIT_TO_ARRAY",
        List.of(List.of(text, text)),
        LogicalTypeId.LIST,
        ErrorBehavior.NEVER,
        ScalarImplementation.REGEXP_SPLIT_TO_ARRAY);
    // The remaining string functions. CONCAT and CONCAT_WS take any number of
    // STRING arguments and never propagate nulls: the definitions skip null arguments.
    for (String name : List.of("CONCAT", "CONCAT_WS")) {
      register(
          descriptors,
          new FunctionDescriptor(
              name,
              FunctionKind.SCALAR,
              List.of(
                  scalar(
                      name,
                      List.of(text),
                      text,
                      NullRule.NEVER_NULL,
                      ErrorBehavior.NEVER,
                      name.equals("CONCAT")
                          ? ScalarImplementation.CONCAT
                          : ScalarImplementation.CONCAT_WS,
                      VectorCapability.STRUCTURAL))));
    }
    registerString(
        descriptors,
        List.of("STRING_SPLIT", "STR_SPLIT", "STRING_TO_ARRAY"),
        List.of(text, text),
        LogicalTypeId.LIST,
        ErrorBehavior.NEVER,
        ScalarImplementation.STRING_SPLIT,
        VectorCapability.STRUCTURAL);
    registerString(
        descriptors,
        List.of("LEVENSHTEIN"),
        List.of(text, text),
        LogicalTypeId.INT64,
        ErrorBehavior.NEVER,
        ScalarImplementation.LEVENSHTEIN,
        VectorCapability.STRUCTURAL);
    FunctionOverload toDate =
        scalar(
            "TO_DATE",
            List.of(LogicalTypeId.STRING),
            LogicalTypeId.DATE,
            NullRule.PROPAGATE,
            ErrorBehavior.CONVERSION,
            ScalarImplementation.TO_DATE,
            VectorCapability.SCALAR_ONLY);
    register(descriptors, new FunctionDescriptor("TO_DATE", FunctionKind.SCALAR, List.of(toDate)));
    // Native SCALAR_FUNCTION_ALIAS: the DATE entry reuses the TO_DATE function set.
    register(descriptors, new FunctionDescriptor("DATE", FunctionKind.SCALAR, List.of(toDate)));
    // Native CastToTimestampFunction: the cast function TIMESTAMP(STRING). It has no kernel: the
    // binder folds a string constant through TimestampText, and any other argument is
    // a run-time string cast.
    register(
        descriptors,
        new FunctionDescriptor(
            "TIMESTAMP",
            FunctionKind.SCALAR,
            List.of(
                unimplemented(
                    "TIMESTAMP", List.of(LogicalTypeId.STRING), LogicalTypeId.TIMESTAMP))));
    // Native's cast function TO_INTERVAL(STRING) with its aliases, one function set. It has no
    // kernel: the binder folds a string constant through IntervalText, and any other
    // argument is a run-time string cast.
    FunctionOverload toInterval =
        unimplemented("TO_INTERVAL", List.of(LogicalTypeId.STRING), LogicalTypeId.INTERVAL);
    for (String name : List.of("TO_INTERVAL", "INTERVAL", "DURATION")) {
      register(descriptors, new FunctionDescriptor(name, FunctionKind.SCALAR, List.of(toInterval)));
    }
    arithmetic(descriptors);
    mathFunctions(descriptors);
    integerCasts(descriptors);
    List<FunctionOverload> count = new ArrayList<>();
    for (LogicalTypeId type : LogicalTypeUtils.ALL_VALID) {
      // Native COUNT counts a node or rel argument by its internal ID (paramRewriteFunc). A
      // path value has no key shape, so COUNT over it stays unimplemented.
      boolean implemented =
          type.support() == TypeSupport.QUERY && type != LogicalTypeId.RECURSIVE_REL;
      for (boolean distinct : new boolean[] {true, false}) {
        count.add(
            aggregate(
                "COUNT",
                List.of(type),
                LogicalTypeId.INT64,
                distinct,
                implemented ? ScalarImplementation.COUNT : ScalarImplementation.UNIMPLEMENTED));
      }
    }
    // Beyond native, which has no such overload: COUNT over a decimal counts its non-null values.
    // Appended after native's overloads, so a COUNT mismatch message lists
    // them last.
    for (boolean distinct : new boolean[] {true, false}) {
      count.add(
          aggregate(
              "COUNT",
              List.of(LogicalTypeId.DECIMAL),
              LogicalTypeId.INT64,
              distinct,
              ScalarImplementation.COUNT));
    }
    register(descriptors, new FunctionDescriptor("COUNT", FunctionKind.AGGREGATE, count));
    register(
        descriptors,
        new FunctionDescriptor(
            "COUNT_STAR",
            FunctionKind.AGGREGATE,
            List.of(
                aggregate(
                    "COUNT_STAR",
                    List.of(),
                    LogicalTypeId.INT64,
                    false,
                    ScalarImplementation.COUNT))));
    sumOrAvg(descriptors, "SUM", ScalarImplementation.SUM);
    sumOrAvg(descriptors, "AVG", ScalarImplementation.AVG);
    minOrMax(descriptors, "MIN", ScalarImplementation.MIN);
    minOrMax(descriptors, "MAX", ScalarImplementation.MAX);
    collect(descriptors);
    listFunctions(descriptors);
    nestedFunctions(descriptors);
    pathFunctions(descriptors);
    // Native src/function/pattern/id_function.cpp: (NODE), (REL), (STRUCT) in that order.
    rewriteSets.put(
        "ID",
        new RewriteFunctionSet(
            "ID",
            List.of(
                List.of(LogicalTypeId.NODE),
                List.of(LogicalTypeId.REL),
                List.of(LogicalTypeId.STRUCT))));
    // Native src/function/pattern/label_function.cpp: LABEL over (NODE), (REL), (STRUCT); LABELS
    // is its alias.
    for (String label : List.of("LABEL", "LABELS")) {
      rewriteSets.put(
          label,
          new RewriteFunctionSet(
              label,
              List.of(
                  List.of(LogicalTypeId.NODE),
                  List.of(LogicalTypeId.REL),
                  List.of(LogicalTypeId.STRUCT))));
    }
    // Native function_collection.cpp registers ID before LENGTH; both are rewrites over their
    // declared parameter types. LENGTH is a rewrite over RECURSIVE_REL.
    FunctionOverload length =
        scalar(
            "LENGTH",
            List.of(LogicalTypeId.RECURSIVE_REL),
            LogicalTypeId.INT64,
            NullRule.PROPAGATE,
            ErrorBehavior.NEVER,
            ScalarImplementation.UNIMPLEMENTED,
            VectorCapability.SCALAR_ONLY);
    register(descriptors, new FunctionDescriptor("LENGTH", FunctionKind.REWRITE, List.of(length)));
    rewriteSets.put(
        "LENGTH", new RewriteFunctionSet("LENGTH", List.of(List.of(LogicalTypeId.RECURSIVE_REL))));
    // Native src/function/pattern/cost_function.cpp: a rewrite over RECURSIVE_REL that only a
    // weighted shortest path defines; its message for every other recursive relationship is bound.
    FunctionOverload cost =
        scalar(
            "COST",
            List.of(LogicalTypeId.RECURSIVE_REL),
            LogicalTypeId.DOUBLE,
            NullRule.PROPAGATE,
            ErrorBehavior.NEVER,
            ScalarImplementation.UNIMPLEMENTED,
            VectorCapability.SCALAR_ONLY);
    register(descriptors, new FunctionDescriptor("COST", FunctionKind.REWRITE, List.of(cost)));
    rewriteSets.put(
        "COST", new RewriteFunctionSet("COST", List.of(List.of(LogicalTypeId.RECURSIVE_REL))));
    // Native src/function/vector_node_rel_functions.cpp: OFFSET(INTERNAL_ID) -> INT64.
    register(
        descriptors,
        new FunctionDescriptor(
            "OFFSET",
            FunctionKind.SCALAR,
            List.of(
                scalar(
                    "OFFSET",
                    List.of(LogicalTypeId.INTERNAL_ID),
                    LogicalTypeId.INT64,
                    NullRule.PROPAGATE,
                    ErrorBehavior.NEVER,
                    ScalarImplementation.OFFSET,
                    VectorCapability.PRIMITIVE_LANES))));
    // Native src/function/pattern/rowid_function.cpp: a rewrite over (NODE), (REL) to OFFSET of
    // the value's internal ID.
    rewriteSets.put(
        "ROWID",
        new RewriteFunctionSet(
            "ROWID", List.of(List.of(LogicalTypeId.NODE), List.of(LogicalTypeId.REL))));
    temporalKernelFunctions(descriptors);
    temporalBuilderFunctions(descriptors);
    temporalTextFunctions(descriptors);
    temporalCastFunctions(descriptors);
    return new BuiltInTables(descriptors, rewriteSets);
  }

  /**
   * The registry version recorded by bound statements: {@link #VERSION}, then {@code +name@version}
   * of each plugin library in registration order.
   */
  public String version() {
    StringBuilder version = new StringBuilder(VERSION);
    for (int i = 1; i < libraries.size(); i++) {
      FunctionLibrary library = libraries.get(i);
      version.append('+').append(library.name()).append('@').append(library.version());
    }
    return version.toString();
  }

  /** The registered descriptor for a case-insensitive name. */
  public Optional<FunctionDescriptor> lookup(String name) {
    return Optional.ofNullable(descriptors.get(upper(name)));
  }

  /** Every registered descriptor, ordered by name. */
  public List<FunctionDescriptor> descriptors() {
    return descriptors.values().stream()
        .sorted(Comparator.comparing(FunctionDescriptor::name))
        .toList();
  }

  /** The registered rewrite function set for a case-insensitive name. */
  public Optional<RewriteFunctionSet> rewrite(String name) {
    return Optional.ofNullable(rewriteSets.get(upper(name)));
  }

  /** Every registered rewrite function set, in native registration order. */
  public List<RewriteFunctionSet> rewriteSets() {
    return List.copyOf(rewriteSets.values());
  }

  /**
   * The native catalog entry kind ({@code SCALAR_FUNCTION_ENTRY}, {@code TABLE_FUNCTION_ENTRY},
   * ...) of a built-in function name at {@code v0.22.1}, or empty when native has no such function.
   */
  public Optional<String> nativeEntryKind(String name) {
    return Optional.ofNullable(nativeEntryKinds.get(upper(name)));
  }

  /** Native {@code StringUtils::getUpper}: ASCII letters only. */
  static String upper(String name) {
    StringBuilder out = new StringBuilder(name.length());
    for (int i = 0; i < name.length(); i++) {
      char c = name.charAt(i);
      out.append(c >= 'a' && c <= 'z' ? (char) (c - ('a' - 'A')) : c);
    }
    return out.toString();
  }

  /**
   * Native {@code vector_arithmetic_functions.cpp}: {@code + - * / % NEGATE} over every numerical
   * type in {@code getNumericalLogicalTypeIDs} order, then each operator's DECIMAL, LIST, STRING,
   * INTERVAL, DATE and TIMESTAMP overloads in native order, and {@code ^} over {@code DOUBLE} only.
   * The numerical overloads of {@code + - * / % NEGATE} over {@link #KERNEL_INTEGERS}, the 128-bit
   * types and the floating types, and the decimal overloads of {@code + - * % NEGATE}, are
   * implemented; the binder gives a decimal overload its result type.
   */
  /**
   * Native's numeric functions of {@code vector_arithmetic_functions.cpp}. {@code ABS}, {@code
   * FLOOR} and {@code CEIL} keep the operand type over every numerical type; over {@code DECIMAL}
   * the binder gives {@code ABS} the operand's type and {@code FLOOR} and {@code CEIL} scale 0.
   * {@code LOG} and {@code LOG10}, {@code CEIL} and {@code CEILING}, {@code ^} and {@code POW} are
   * aliases, as in native: an alias binds to its function's overloads and carries that function's
   * name.
   */
  private static void mathFunctions(Map<String, FunctionDescriptor> descriptors) {
    LogicalTypeId dbl = LogicalTypeId.DOUBLE;
    LogicalTypeId i64 = LogicalTypeId.INT64;
    record Same(
        String name,
        String bound,
        ScalarImplementation implementation,
        ScalarImplementation decimal,
        boolean checksSigned) {}
    for (Same function :
        List.of(
            new Same("ABS", "ABS", ScalarImplementation.ABS, ScalarImplementation.ABS, true),
            new Same(
                "FLOOR",
                "FLOOR",
                ScalarImplementation.FLOOR,
                ScalarImplementation.DECIMAL_FLOOR,
                false),
            new Same(
                "CEIL",
                "CEIL",
                ScalarImplementation.CEIL,
                ScalarImplementation.DECIMAL_CEIL,
                false),
            new Same(
                "CEILING",
                "CEIL",
                ScalarImplementation.CEIL,
                ScalarImplementation.DECIMAL_CEIL,
                false))) {
      List<FunctionOverload> overloads = new ArrayList<>();
      for (LogicalTypeId type : NUMERICAL) {
        boolean signed =
            type == LogicalTypeId.INT64
                || type == LogicalTypeId.INT32
                || type == LogicalTypeId.INT16
                || type == LogicalTypeId.INT8
                || type == LogicalTypeId.SERIAL;
        signed |= type == LogicalTypeId.INT128;
        overloads.add(
            scalar(
                function.bound(),
                List.of(type),
                type,
                NullRule.PROPAGATE,
                function.checksSigned() && signed ? ErrorBehavior.OVERFLOW : ErrorBehavior.NEVER,
                function.implementation(),
                VectorCapability.SCALAR_ONLY));
      }
      overloads.add(
          scalar(
              function.bound(),
              List.of(LogicalTypeId.DECIMAL),
              LogicalTypeId.DECIMAL,
              NullRule.PROPAGATE,
              ErrorBehavior.NEVER,
              function.decimal(),
              // Decimal ABS runs its width's integer kernel; FLOOR and CEIL have decimal kernels.
              function.decimal() == ScalarImplementation.ABS
                  ? VectorCapability.SCALAR_ONLY
                  : VectorCapability.PRIMITIVE_LANES));
      register(
          descriptors, new FunctionDescriptor(function.name(), FunctionKind.SCALAR, overloads));
    }
    register(
        descriptors,
        new FunctionDescriptor(
            "SIGN",
            FunctionKind.SCALAR,
            List.of(
                math("SIGN", List.of(i64), i64, ScalarImplementation.SIGN),
                math("SIGN", List.of(dbl), i64, ScalarImplementation.SIGN),
                math("SIGN", List.of(LogicalTypeId.FLOAT), i64, ScalarImplementation.SIGN))));
    record Unary(String name, String bound, ScalarImplementation implementation) {}
    for (Unary function :
        List.of(
            new Unary("SQRT", "SQRT", ScalarImplementation.SQRT),
            new Unary("CBRT", "CBRT", ScalarImplementation.CBRT),
            new Unary("LN", "LN", ScalarImplementation.LN),
            new Unary("LOG", "LOG", ScalarImplementation.LOG10),
            new Unary("LOG10", "LOG", ScalarImplementation.LOG10),
            new Unary("LOG2", "LOG2", ScalarImplementation.LOG2),
            new Unary("SIN", "SIN", ScalarImplementation.SIN),
            new Unary("COS", "COS", ScalarImplementation.COS),
            new Unary("TAN", "TAN", ScalarImplementation.TAN),
            new Unary("COT", "COT", ScalarImplementation.COT),
            new Unary("ASIN", "ASIN", ScalarImplementation.ASIN),
            new Unary("ACOS", "ACOS", ScalarImplementation.ACOS),
            new Unary("ATAN", "ATAN", ScalarImplementation.ATAN),
            new Unary("DEGREES", "DEGREES", ScalarImplementation.DEGREES),
            new Unary("RADIANS", "RADIANS", ScalarImplementation.RADIANS),
            new Unary("EVEN", "EVEN", ScalarImplementation.EVEN),
            new Unary("GAMMA", "GAMMA", ScalarImplementation.GAMMA),
            new Unary("LGAMMA", "LGAMMA", ScalarImplementation.LGAMMA))) {
      register(
          descriptors,
          new FunctionDescriptor(
              function.name(),
              FunctionKind.SCALAR,
              List.of(math(function.bound(), List.of(dbl), dbl, function.implementation()))));
    }
    register(
        descriptors,
        new FunctionDescriptor(
            "ATAN2",
            FunctionKind.SCALAR,
            List.of(math("ATAN2", List.of(dbl, dbl), dbl, ScalarImplementation.ATAN2))));
    register(
        descriptors,
        new FunctionDescriptor(
            "ROUND",
            FunctionKind.SCALAR,
            List.of(math("ROUND", List.of(dbl, i64), dbl, ScalarImplementation.ROUND))));
    register(
        descriptors,
        new FunctionDescriptor(
            "FACTORIAL",
            FunctionKind.SCALAR,
            List.of(
                scalar(
                    "FACTORIAL",
                    List.of(i64),
                    i64,
                    NullRule.PROPAGATE,
                    ErrorBehavior.OVERFLOW,
                    ScalarImplementation.FACTORIAL,
                    VectorCapability.SCALAR_ONLY))));
    register(
        descriptors,
        new FunctionDescriptor(
            "PI",
            FunctionKind.SCALAR,
            List.of(math("PI", List.of(), dbl, ScalarImplementation.PI))));
    // Native POW is an alias of the ^ operator: it binds to the operator's overload.
    register(
        descriptors,
        new FunctionDescriptor(
            "POW",
            FunctionKind.SCALAR,
            List.of(math("^", List.of(dbl, dbl), dbl, ScalarImplementation.POWER))));
    for (Unary function :
        List.of(
            new Unary("BITWISE_AND", "BITWISE_AND", ScalarImplementation.BITWISE_AND),
            new Unary("BITWISE_OR", "BITWISE_OR", ScalarImplementation.BITWISE_OR),
            new Unary("BITWISE_XOR", "BITWISE_XOR", ScalarImplementation.BITWISE_XOR),
            new Unary("BITSHIFT_LEFT", "BITSHIFT_LEFT", ScalarImplementation.BITSHIFT_LEFT),
            new Unary("BITSHIFT_RIGHT", "BITSHIFT_RIGHT", ScalarImplementation.BITSHIFT_RIGHT))) {
      register(
          descriptors,
          new FunctionDescriptor(
              function.name(),
              FunctionKind.SCALAR,
              List.of(math(function.name(), List.of(i64, i64), i64, function.implementation()))));
    }
    register(
        descriptors,
        new FunctionDescriptor(
            "XOR",
            FunctionKind.SCALAR,
            List.of(
                scalar(
                    "XOR",
                    List.of(LogicalTypeId.BOOL, LogicalTypeId.BOOL),
                    LogicalTypeId.BOOL,
                    NullRule.PROPAGATE,
                    ErrorBehavior.NEVER,
                    ScalarImplementation.XOR,
                    VectorCapability.PRIMITIVE_LANES))));
  }

  /** An infallible, null-propagating numeric function overload. */
  private static FunctionOverload math(
      String name,
      List<LogicalTypeId> parameters,
      LogicalTypeId returnType,
      ScalarImplementation implementation) {
    return scalar(
        name,
        parameters,
        returnType,
        NullRule.PROPAGATE,
        ErrorBehavior.NEVER,
        implementation,
        VectorCapability.SCALAR_ONLY);
  }

  private static void arithmetic(Map<String, FunctionDescriptor> descriptors) {
    LogicalTypeId int64 = LogicalTypeId.INT64;
    LogicalTypeId date = LogicalTypeId.DATE;
    LogicalTypeId interval = LogicalTypeId.INTERVAL;
    LogicalTypeId timestamp = LogicalTypeId.TIMESTAMP;
    List<FunctionOverload> add = numerical("+", ScalarImplementation.ADD, 2);
    add.add(decimal("+", ScalarImplementation.ADD, 2, ErrorBehavior.OVERFLOW));
    add.add(unimplemented("+", List.of(LogicalTypeId.LIST, LogicalTypeId.LIST)));
    add.add(unimplemented("+", List.of(LogicalTypeId.STRING, LogicalTypeId.STRING)));
    add.add(intervalOperator("+", ScalarImplementation.ADD, interval, interval, interval));
    add.add(intervalOperator("+", ScalarImplementation.ADD, date, int64, date));
    add.add(intervalOperator("+", ScalarImplementation.ADD, int64, date, date));
    add.add(intervalOperator("+", ScalarImplementation.ADD, date, interval, date));
    add.add(intervalOperator("+", ScalarImplementation.ADD, interval, date, date));
    add.add(intervalOperator("+", ScalarImplementation.ADD, timestamp, interval, timestamp));
    add.add(intervalOperator("+", ScalarImplementation.ADD, interval, timestamp, timestamp));
    register(descriptors, new FunctionDescriptor("+", FunctionKind.SCALAR, add));
    List<FunctionOverload> subtract = numerical("-", ScalarImplementation.SUBTRACT, 2);
    subtract.add(decimal("-", ScalarImplementation.SUBTRACT, 2, ErrorBehavior.OVERFLOW));
    subtract.add(intervalOperator("-", ScalarImplementation.DATE_DIFF, date, date, int64));
    subtract.add(intervalOperator("-", ScalarImplementation.SUBTRACT, date, int64, date));
    subtract.add(intervalOperator("-", ScalarImplementation.SUBTRACT, date, interval, date));
    subtract.add(
        intervalOperator("-", ScalarImplementation.TIMESTAMP_DIFF, timestamp, timestamp, interval));
    subtract.add(
        intervalOperator("-", ScalarImplementation.SUBTRACT, timestamp, interval, timestamp));
    subtract.add(
        intervalOperator("-", ScalarImplementation.SUBTRACT, interval, interval, interval));
    register(descriptors, new FunctionDescriptor("-", FunctionKind.SCALAR, subtract));
    // An instant keeps its type. The binder selects these before native's matching,
    // so native's overload lists in mismatch messages stay as they are.
    LogicalTypeId instant = LogicalTypeId.TIMESTAMP_TZ;
    register(
        descriptors,
        new FunctionDescriptor(
            "_INSTANT_PLUS",
            FunctionKind.SCALAR,
            List.of(
                intervalOperator("+", ScalarImplementation.ADD, instant, interval, instant),
                intervalOperator("+", ScalarImplementation.ADD, interval, instant, instant))));
    register(
        descriptors,
        new FunctionDescriptor(
            "_INSTANT_MINUS",
            FunctionKind.SCALAR,
            List.of(
                intervalOperator("-", ScalarImplementation.SUBTRACT, instant, interval, instant),
                intervalOperator(
                    "-", ScalarImplementation.TIMESTAMP_DIFF, instant, instant, interval))));
    List<FunctionOverload> multiply = numerical("*", ScalarImplementation.MULTIPLY, 2);
    // The product's precision p1 + p2 + 1 holds every product, so it cannot overflow.
    multiply.add(decimal("*", ScalarImplementation.MULTIPLY, 2, ErrorBehavior.NEVER));
    // Beyond native, after every native overload so the match tie-break keeps NULL * 2 at INT64.
    multiply.add(intervalOperator("*", ScalarImplementation.MULTIPLY, interval, int64, interval));
    multiply.add(intervalOperator("*", ScalarImplementation.MULTIPLY, int64, interval, interval));
    register(descriptors, new FunctionDescriptor("*", FunctionKind.SCALAR, multiply));
    List<FunctionOverload> divide = numerical("/", ScalarImplementation.DIVIDE, 2);
    divide.add(intervalOperator("/", ScalarImplementation.DIVIDE, interval, int64, interval));
    // Beyond native, whose decimal overload is commented out ("drop to double division for now"):
    // last, so NULL / 2 keeps native's INT64 overload and mismatch messages list it last.
    divide.add(decimal("/", ScalarImplementation.DIVIDE, 2, ErrorBehavior.RUNTIME));
    register(descriptors, new FunctionDescriptor("/", FunctionKind.SCALAR, divide));
    List<FunctionOverload> modulo = numerical("%", ScalarImplementation.MODULO, 2);
    modulo.add(decimal("%", ScalarImplementation.MODULO, 2, ErrorBehavior.RUNTIME));
    register(descriptors, new FunctionDescriptor("%", FunctionKind.SCALAR, modulo));
    register(
        descriptors,
        new FunctionDescriptor(
            "^",
            FunctionKind.SCALAR,
            List.of(
                scalar(
                    "^",
                    List.of(LogicalTypeId.DOUBLE, LogicalTypeId.DOUBLE),
                    LogicalTypeId.DOUBLE,
                    NullRule.PROPAGATE,
                    ErrorBehavior.NEVER,
                    ScalarImplementation.POWER,
                    VectorCapability.SCALAR_ONLY))));
    List<FunctionOverload> negate = numerical("NEGATE", ScalarImplementation.NEGATE, 1);
    // A decimal negates through its physical integer kernel, which carries the overflow check.
    negate.add(decimal("NEGATE", ScalarImplementation.NEGATE, 1, ErrorBehavior.OVERFLOW));
    register(descriptors, new FunctionDescriptor("NEGATE", FunctionKind.SCALAR, negate));
  }

  /**
   * Native {@code getBinaryFunction} or {@code getUnaryFunction} over each numerical type: the
   * operand type repeated {@code arity} times, returning the operand type. The overloads over
   * {@link #KERNEL_INTEGERS} carry {@code implementation}.
   */
  private static List<FunctionOverload> numerical(
      String name, ScalarImplementation implementation, int arity) {
    List<FunctionOverload> overloads = new ArrayList<>();
    boolean divides =
        implementation == ScalarImplementation.DIVIDE
            || implementation == ScalarImplementation.MODULO;
    for (LogicalTypeId type : NUMERICAL) {
      List<LogicalTypeId> parameters = java.util.Collections.nCopies(arity, type);
      if (KERNEL_INTEGERS.contains(type) || WIDE_INTEGERS.contains(type)) {
        // Unsigned negation is checked as well.
        overloads.add(
            scalar(
                name,
                parameters,
                type,
                NullRule.PROPAGATE,
                divides ? ErrorBehavior.RUNTIME : ErrorBehavior.OVERFLOW,
                implementation,
                VectorCapability.PRIMITIVE_LANES));
      } else if (type == LogicalTypeId.DOUBLE || type == LogicalTypeId.FLOAT) {
        // Floating arithmetic is unchecked IEEE.
        overloads.add(
            scalar(
                name,
                parameters,
                type,
                NullRule.PROPAGATE,
                ErrorBehavior.NEVER,
                implementation,
                VectorCapability.PRIMITIVE_LANES));
      } else {
        overloads.add(unimplemented(name, parameters));
      }
    }
    return overloads;
  }

  /** A decimal arithmetic overload; the binder computes its result's precision and scale. */
  private static FunctionOverload decimal(
      String name, ScalarImplementation implementation, int arity, ErrorBehavior errorBehavior) {
    return scalar(
        name,
        java.util.Collections.nCopies(arity, LogicalTypeId.DECIMAL),
        LogicalTypeId.DECIMAL,
        NullRule.PROPAGATE,
        errorBehavior,
        implementation,
        VectorCapability.PRIMITIVE_LANES);
  }

  /**
   * An implemented {@code INTERVAL}, {@code DATE} or {@code TIMESTAMP} operator. Its error behavior
   * is that of its kernel descriptor.
   */
  private static FunctionOverload intervalOperator(
      String name,
      ScalarImplementation implementation,
      LogicalTypeId left,
      LogicalTypeId right,
      LogicalTypeId result) {
    boolean difference =
        implementation == ScalarImplementation.DATE_DIFF
            || implementation == ScalarImplementation.TIMESTAMP_DIFF;
    ErrorBehavior errors =
        difference
            ? ErrorBehavior.NEVER
            : implementation == ScalarImplementation.DIVIDE
                ? ErrorBehavior.RUNTIME
                : ErrorBehavior.OVERFLOW;
    return scalar(
        name,
        List.of(left, right),
        result,
        NullRule.PROPAGATE,
        errors,
        implementation,
        VectorCapability.PRIMITIVE_LANES);
  }

  /**
   * The internal kernel functions, which only the temporal binder reaches: their names start with
   * an underscore and are not in the native name list, so a query cannot call them. A unit is their
   * first {@code INT32} argument.
   */
  private static void temporalKernelFunctions(Map<String, FunctionDescriptor> descriptors) {
    LogicalTypeId i32 = LogicalTypeId.INT32;
    LogicalTypeId i64 = LogicalTypeId.INT64;
    LogicalTypeId date = LogicalTypeId.DATE;
    LogicalTypeId timestamp = LogicalTypeId.TIMESTAMP;
    LogicalTypeId tz = LogicalTypeId.TIMESTAMP_TZ;
    LogicalTypeId interval = LogicalTypeId.INTERVAL;
    ErrorBehavior never = ErrorBehavior.NEVER;
    ErrorBehavior overflow = ErrorBehavior.OVERFLOW;
    ScalarImplementation part = ScalarImplementation.TEMPORAL_PART;
    ScalarImplementation trunc = ScalarImplementation.TEMPORAL_TRUNC;
    temporalKernel(
        descriptors,
        "_TEMPORAL_PART",
        temporalOverload("_TEMPORAL_PART", List.of(i32, date), i32, never, part),
        temporalOverload("_TEMPORAL_PART", List.of(i32, timestamp), i32, never, part));
    temporalKernel(
        descriptors,
        "_TEMPORAL_SECOND_PART",
        temporalOverload(
            "_TEMPORAL_SECOND_PART",
            List.of(timestamp),
            LogicalTypeId.DECIMAL,
            never,
            ScalarImplementation.TEMPORAL_SECOND_PART));
    temporalKernel(
        descriptors,
        "_INTERVAL_PART",
        temporalOverload(
            "_INTERVAL_PART",
            List.of(i32, interval),
            i32,
            overflow,
            ScalarImplementation.INTERVAL_PART));
    temporalKernel(
        descriptors,
        "_INTERVAL_SECOND_PART",
        temporalOverload(
            "_INTERVAL_SECOND_PART",
            List.of(interval),
            LogicalTypeId.DECIMAL,
            never,
            ScalarImplementation.INTERVAL_SECOND_PART));
    temporalKernel(
        descriptors,
        "_TEMPORAL_TRUNC",
        temporalOverload("_TEMPORAL_TRUNC", List.of(i32, date), date, overflow, trunc),
        temporalOverload("_TEMPORAL_TRUNC", List.of(i32, timestamp), timestamp, overflow, trunc));
    temporalKernel(
        descriptors,
        "_LAST_DAY",
        temporalOverload("_LAST_DAY", List.of(date), date, overflow, ScalarImplementation.LAST_DAY),
        temporalOverload(
            "_LAST_DAY", List.of(timestamp), date, overflow, ScalarImplementation.LAST_DAY));
    temporalKernel(
        descriptors,
        "_MAKE_DATE",
        temporalOverload(
            "_MAKE_DATE",
            List.of(i64, i64, i64),
            date,
            ErrorBehavior.RUNTIME,
            ScalarImplementation.MAKE_DATE));
    temporalKernel(
        descriptors,
        "_FROM_EPOCH",
        temporalOverload(
            "_FROM_EPOCH", List.of(i32, i64), tz, overflow, ScalarImplementation.FROM_EPOCH));
    temporalKernel(
        descriptors,
        "_TO_EPOCH",
        temporalOverload("_TO_EPOCH", List.of(i32, tz), i64, never, ScalarImplementation.TO_EPOCH));
    temporalKernel(
        descriptors,
        "_UNIX_DATE",
        temporalOverload("_UNIX_DATE", List.of(date), i64, never, ScalarImplementation.UNIX_DATE));
    temporalKernel(
        descriptors,
        "_DATE_FROM_UNIX_DATE",
        temporalOverload(
            "_DATE_FROM_UNIX_DATE",
            List.of(i64),
            date,
            overflow,
            ScalarImplementation.DATE_FROM_UNIX_DATE));
  }

  private static void temporalBuilderFunctions(Map<String, FunctionDescriptor> descriptors) {
    LogicalTypeId interval = LogicalTypeId.INTERVAL;
    ScalarImplementation bucket = ScalarImplementation.TIME_BUCKET;
    LogicalTypeId tz = LogicalTypeId.TIMESTAMP_TZ;
    LogicalTypeId timestamp = LogicalTypeId.TIMESTAMP;
    LogicalTypeId i64 = LogicalTypeId.INT64;
    ErrorBehavior overflow = ErrorBehavior.OVERFLOW;
    temporalKernel(
        descriptors,
        "_INSTANT_TRUNC",
        temporalOverload(
            "_INSTANT_TRUNC",
            List.of(LogicalTypeId.INT32, i64, tz),
            tz,
            overflow,
            ScalarImplementation.INSTANT_TRUNC));
    temporalKernel(
        descriptors,
        "_IS_NOT_FINITE",
        temporalOverload(
            "_IS_NOT_FINITE",
            List.of(LogicalTypeId.DOUBLE),
            LogicalTypeId.BOOL,
            ErrorBehavior.NEVER,
            ScalarImplementation.IS_NOT_FINITE));
    temporalKernel(
        descriptors,
        "_FROM_EPOCH_SECONDS",
        temporalOverload(
            "_FROM_EPOCH_SECONDS",
            List.of(LogicalTypeId.DOUBLE),
            tz,
            ErrorBehavior.RUNTIME,
            ScalarImplementation.FROM_EPOCH_SECONDS));
    temporalKernel(
        descriptors,
        "_MONTHS_BETWEEN",
        temporalOverload(
            "_MONTHS_BETWEEN",
            List.of(timestamp, timestamp, LogicalTypeId.BOOL),
            LogicalTypeId.DOUBLE,
            ErrorBehavior.NEVER,
            ScalarImplementation.MONTHS_BETWEEN));
    temporalKernel(
        descriptors,
        "_MAKE_TIMESTAMP",
        temporalOverload(
            "_MAKE_TIMESTAMP",
            List.of(i64, i64, i64, i64, i64, LogicalTypeId.DOUBLE, i64),
            tz,
            ErrorBehavior.RUNTIME,
            ScalarImplementation.MAKE_TIMESTAMP));
    temporalKernel(
        descriptors,
        "_NEXT_DAY",
        temporalOverload(
            "_NEXT_DAY",
            List.of(LogicalTypeId.DATE, LogicalTypeId.STRING),
            LogicalTypeId.DATE,
            ErrorBehavior.RUNTIME,
            ScalarImplementation.NEXT_DAY));
    temporalKernel(
        descriptors,
        "_ZONE_HANDLE",
        temporalOverload(
            "_ZONE_HANDLE",
            List.of(LogicalTypeId.STRING),
            i64,
            ErrorBehavior.RUNTIME,
            ScalarImplementation.ZONE_HANDLE));
    temporalKernel(
        descriptors,
        "_INSTANT_TO_LOCAL",
        temporalOverload(
            "_INSTANT_TO_LOCAL",
            List.of(i64, tz),
            timestamp,
            overflow,
            ScalarImplementation.INSTANT_TO_LOCAL));
    temporalKernel(
        descriptors,
        "_LOCAL_TO_INSTANT",
        temporalOverload(
            "_LOCAL_TO_INSTANT",
            List.of(i64, timestamp),
            tz,
            overflow,
            ScalarImplementation.LOCAL_TO_INSTANT),
        temporalOverload(
            "_LOCAL_TO_INSTANT",
            List.of(i64, tz),
            tz,
            overflow,
            ScalarImplementation.LOCAL_TO_INSTANT));
    temporalKernel(
        descriptors,
        "_INSTANT_ADD_INTERVAL",
        temporalOverload(
            "_INSTANT_ADD_INTERVAL",
            List.of(i64, tz, interval),
            tz,
            overflow,
            ScalarImplementation.INSTANT_ADD_INTERVAL));
    temporalKernel(
        descriptors,
        "_INSTANT_SUBTRACT_INTERVAL",
        temporalOverload(
            "_INSTANT_SUBTRACT_INTERVAL",
            List.of(i64, tz, interval),
            tz,
            overflow,
            ScalarImplementation.INSTANT_SUBTRACT_INTERVAL));
    temporalKernel(
        descriptors,
        "_INTERVAL_OF",
        temporalOverload(
            "_INTERVAL_OF",
            List.of(LogicalTypeId.INT32, LogicalTypeId.INT64),
            interval,
            ErrorBehavior.OVERFLOW,
            ScalarImplementation.INTERVAL_OF));
    temporalKernel(
        descriptors,
        "_TIME_BUCKET",
        temporalOverload(
            "_TIME_BUCKET",
            List.of(interval, LogicalTypeId.DATE),
            LogicalTypeId.DATE,
            ErrorBehavior.OVERFLOW,
            bucket),
        temporalOverload(
            "_TIME_BUCKET",
            List.of(interval, LogicalTypeId.TIMESTAMP),
            LogicalTypeId.TIMESTAMP,
            ErrorBehavior.OVERFLOW,
            bucket),
        temporalOverload(
            "_TIME_BUCKET",
            List.of(interval, LogicalTypeId.TIMESTAMP_TZ),
            LogicalTypeId.TIMESTAMP_TZ,
            ErrorBehavior.OVERFLOW,
            bucket));
  }

  private static void temporalTextFunctions(Map<String, FunctionDescriptor> descriptors) {
    LogicalTypeId i64 = LogicalTypeId.INT64;
    LogicalTypeId text = LogicalTypeId.STRING;
    LogicalTypeId date = LogicalTypeId.DATE;
    LogicalTypeId timestamp = LogicalTypeId.TIMESTAMP;
    LogicalTypeId tz = LogicalTypeId.TIMESTAMP_TZ;
    LogicalTypeId interval = LogicalTypeId.INTERVAL;
    ErrorBehavior never = ErrorBehavior.NEVER;
    ErrorBehavior runtime = ErrorBehavior.RUNTIME;
    textKernel(
        descriptors,
        "_DAY_NAME",
        ScalarImplementation.DAY_NAME,
        never,
        text,
        List.of(date),
        List.of(timestamp));
    textKernel(
        descriptors,
        "_MONTH_NAME",
        ScalarImplementation.MONTH_NAME,
        never,
        text,
        List.of(date),
        List.of(timestamp));
    textKernel(
        descriptors,
        "_INTERVAL_TO_TEXT",
        ScalarImplementation.INTERVAL_TO_TEXT,
        never,
        text,
        List.of(interval));
    textKernel(
        descriptors,
        "_TEXT_TO_INTERVAL",
        ScalarImplementation.TEXT_TO_INTERVAL,
        runtime,
        interval,
        List.of(text));
    textKernel(
        descriptors,
        "_FORMAT_LOCAL",
        ScalarImplementation.FORMAT_LOCAL,
        runtime,
        text,
        List.of(i64, timestamp, text));
    textKernel(
        descriptors,
        "_FORMAT_INSTANT",
        ScalarImplementation.FORMAT_INSTANT,
        runtime,
        text,
        List.of(i64, tz, text));
    textKernel(
        descriptors,
        "_PARSE_DATE_PATTERN",
        ScalarImplementation.PARSE_DATE_PATTERN,
        runtime,
        date,
        List.of(text, text, i64));
    textKernel(
        descriptors,
        "_PARSE_INSTANT_PATTERN",
        ScalarImplementation.PARSE_INSTANT_PATTERN,
        runtime,
        tz,
        List.of(text, text, i64));
    temporalKernel(
        descriptors,
        "_PARSE_DATE_DEFAULT",
        temporalOverload(
            "_PARSE_DATE_DEFAULT",
            List.of(text),
            date,
            runtime,
            ScalarImplementation.PARSE_DATE_DEFAULT));
    temporalKernel(
        descriptors,
        "_PARSE_INSTANT_DEFAULT",
        temporalOverload(
            "_PARSE_INSTANT_DEFAULT",
            List.of(text, i64),
            tz,
            runtime,
            ScalarImplementation.PARSE_INSTANT_DEFAULT));
  }

  private static void temporalCastFunctions(Map<String, FunctionDescriptor> descriptors) {
    temporalKernel(
        descriptors,
        "_PARSE_TIMESTAMP_TEXT",
        temporalOverload(
            "_PARSE_TIMESTAMP_TEXT",
            List.of(LogicalTypeId.STRING),
            LogicalTypeId.TIMESTAMP,
            ErrorBehavior.RUNTIME,
            ScalarImplementation.PARSE_TIMESTAMP_TEXT));
  }

  @SafeVarargs
  private static void textKernel(
      Map<String, FunctionDescriptor> descriptors,
      String name,
      ScalarImplementation implementation,
      ErrorBehavior errors,
      LogicalTypeId result,
      List<LogicalTypeId>... parameters) {
    List<FunctionOverload> overloads = new ArrayList<>();
    for (List<LogicalTypeId> types : parameters) {
      overloads.add(
          scalar(
              name,
              types,
              result,
              NullRule.PROPAGATE,
              errors,
              implementation,
              VectorCapability.STRUCTURAL));
    }
    register(descriptors, new FunctionDescriptor(name, FunctionKind.SCALAR, overloads));
  }

  private static void temporalKernel(
      Map<String, FunctionDescriptor> descriptors, String name, FunctionOverload... overloads) {
    register(descriptors, new FunctionDescriptor(name, FunctionKind.SCALAR, List.of(overloads)));
  }

  private static FunctionOverload temporalOverload(
      String name,
      List<LogicalTypeId> parameters,
      LogicalTypeId result,
      ErrorBehavior errors,
      ScalarImplementation implementation) {
    return scalar(
        name,
        parameters,
        result,
        NullRule.PROPAGATE,
        errors,
        implementation,
        VectorCapability.PRIMITIVE_LANES);
  }

  /** Registers a list function of one name and no alias. */
  private static void registerList(
      Map<String, FunctionDescriptor> descriptors, String name, FunctionOverload... overloads) {
    register(descriptors, new FunctionDescriptor(name, FunctionKind.SCALAR, List.of(overloads)));
  }

  /** An unimplemented arithmetic overload returning its first parameter type. */
  private static FunctionOverload unimplemented(String name, List<LogicalTypeId> parameters) {
    return unimplemented(name, parameters, parameters.get(0));
  }

  private static FunctionOverload unimplemented(
      String name, List<LogicalTypeId> parameters, LogicalTypeId returnType) {
    return scalar(
        name,
        parameters,
        returnType,
        NullRule.PROPAGATE,
        ErrorBehavior.RUNTIME,
        ScalarImplementation.UNIMPLEMENTED,
        VectorCapability.SCALAR_ONLY);
  }

  private static void comparison(
      Map<String, FunctionDescriptor> descriptors, String name, ScalarImplementation operator) {
    List<FunctionOverload> overloads = new ArrayList<>();
    for (LogicalTypeId type : LogicalTypeUtils.ALL_VALID) {
      // Overloads over types outside QUERY stay registered (native matching and mismatch
      // messages need them) but are unimplemented. NODE, REL and RECURSIVE_REL are QUERY rows but
      // have no scalar comparison: native rewrites a pattern operand to its internal ID before
      // matching, and value comparison over graph structs is not implemented.
      boolean implemented =
          type.support() == TypeSupport.QUERY
              && type != LogicalTypeId.NODE
              && type != LogicalTypeId.REL
              && type != LogicalTypeId.RECURSIVE_REL;
      VectorCapability capability =
          !implemented
              ? VectorCapability.SCALAR_ONLY
              : type == LogicalTypeId.STRING
                      || type == LogicalTypeId.BLOB
                      || type == LogicalTypeId.JSON
                  ? VectorCapability.BYTE_STRING_KERNEL
                  : LogicalTypeUtils.isNested(type)
                      ? VectorCapability.STRUCTURAL
                      : VectorCapability.PRIMITIVE_LANES;
      overloads.add(
          scalar(
              name,
              List.of(type, type),
              LogicalTypeId.BOOL,
              NullRule.PROPAGATE,
              ErrorBehavior.NEVER,
              implemented ? operator : ScalarImplementation.UNIMPLEMENTED,
              capability));
    }
    // Decimals compare as their scaled integers, once the binder has cast both to one type.
    overloads.add(
        scalar(
            name,
            List.of(LogicalTypeId.DECIMAL, LogicalTypeId.DECIMAL),
            LogicalTypeId.BOOL,
            NullRule.PROPAGATE,
            ErrorBehavior.NEVER,
            operator,
            VectorCapability.PRIMITIVE_LANES));
    // Beyond native: the exact comparisons between mismatched exact types,
    // whose native common type is DOUBLE. The binder chooses them directly, after casting a
    // narrower integer to INT128 and a narrower decimal to precision 38; native matching never
    // reaches them, since it matches a comparison over two operands of one combined type.
    for (List<LogicalTypeId> pair : EXACT_COMPARISON_PAIRS) {
      overloads.add(
          scalar(
              name,
              pair,
              LogicalTypeId.BOOL,
              NullRule.PROPAGATE,
              ErrorBehavior.NEVER,
              operator,
              VectorCapability.PRIMITIVE_LANES));
    }
    register(descriptors, new FunctionDescriptor(name, FunctionKind.SCALAR, overloads));
  }

  /**
   * The exact comparison overload of the comparison {@code name} over two mismatched exact operand
   * types, each {@code INT128}, {@code UINT128} or {@code DECIMAL}; empty for any other pair.
   */
  public Optional<FunctionOverload> exactComparison(
      String name, LogicalTypeId left, LogicalTypeId right) {
    List<LogicalTypeId> pair = List.of(left, right);
    if (!EXACT_COMPARISON_PAIRS.contains(pair)
        && !(left == LogicalTypeId.DECIMAL && right == LogicalTypeId.DECIMAL)) {
      return Optional.empty();
    }
    return lookup(name)
        .flatMap(
            descriptor ->
                descriptor.overloads().stream()
                    .filter(overload -> overload.parameterTypes().equals(pair))
                    .findFirst());
  }

  /**
   * The list and array functions, from {@code src/function/list} and {@code src/function/array} at
   * {@code v0.22.1}, with native overload order and native function names: an alias entry ({@code
   * SCALAR_FUNCTION_ALIAS}, such as {@code CARDINALITY}) and an {@code ARRAY_*} entry that inherits
   * its list function's set (such as {@code ARRAY_CONCAT}) both reuse the overloads named after the
   * list function. Overloads over strings and maps, and {@code RANGE} over integer types other than
   * {@code INT64}, are registered unimplemented. The complete result and parameter types come from
   * the binder's native bind rules; the IDs here drive matching.
   */
  private static void listFunctions(Map<String, FunctionDescriptor> descriptors) {
    LogicalTypeId list = LogicalTypeId.LIST;
    LogicalTypeId array = LogicalTypeId.ARRAY;
    LogicalTypeId any = LogicalTypeId.ANY;
    LogicalTypeId int64 = LogicalTypeId.INT64;
    LogicalTypeId string = LogicalTypeId.STRING;
    register(
        descriptors,
        new FunctionDescriptor(
            "LIST_CREATION",
            FunctionKind.SCALAR,
            List.of(
                listOverload(
                    "LIST_CREATION", List.of(any), list, ScalarImplementation.LIST_CREATION))));
    register(
        descriptors,
        new FunctionDescriptor(
            "ARRAY_VALUE",
            FunctionKind.SCALAR,
            List.of(
                listOverload(
                    "ARRAY_VALUE", List.of(any), array, ScalarImplementation.ARRAY_VALUE))));
    List<FunctionOverload> size =
        List.of(
            listOverload("SIZE", List.of(list), int64, ScalarImplementation.LIST_SIZE),
            listOverload("SIZE", List.of(array), int64, ScalarImplementation.LIST_SIZE),
            // A MAP is physically a LIST of entries, so its size is the list size kernel.
            listOverload("SIZE", List.of(LogicalTypeId.MAP), int64, ScalarImplementation.LIST_SIZE),
            scalar(
                "SIZE",
                List.of(string),
                int64,
                NullRule.PROPAGATE,
                ErrorBehavior.NEVER,
                ScalarImplementation.STRING_SIZE,
                VectorCapability.STRUCTURAL));
    registerAll(descriptors, size, "SIZE", "CARDINALITY");
    List<FunctionOverload> extract =
        List.of(
            listOverload(
                "LIST_EXTRACT", List.of(list, int64), any, ScalarImplementation.LIST_EXTRACT),
            scalar(
                "LIST_EXTRACT",
                List.of(string, int64),
                string,
                NullRule.PROPAGATE,
                ErrorBehavior.NEVER,
                ScalarImplementation.STRING_LIST_EXTRACT,
                VectorCapability.STRUCTURAL),
            listOverload(
                "LIST_EXTRACT", List.of(array, int64), any, ScalarImplementation.LIST_EXTRACT));
    registerAll(descriptors, extract, "LIST_EXTRACT", "LIST_ELEMENT");
    List<FunctionOverload> slice =
        List.of(
            listOverload(
                "LIST_SLICE", List.of(list, int64, int64), list, ScalarImplementation.LIST_SLICE),
            listOverload(
                "LIST_SLICE", List.of(array, int64, int64), list, ScalarImplementation.LIST_SLICE),
            listOverload(
                "LIST_SLICE",
                List.of(string, int64, int64),
                string,
                ScalarImplementation.UNIMPLEMENTED));
    registerAll(descriptors, slice, "LIST_SLICE", "ARRAY_SLICE");
    registerAll(
        descriptors,
        List.of(
            listOverload(
                "LIST_CONTAINS",
                List.of(list, any),
                LogicalTypeId.BOOL,
                ScalarImplementation.LIST_CONTAINS)),
        "LIST_CONTAINS",
        "LIST_HAS",
        "ARRAY_CONTAINS",
        "ARRAY_HAS");
    registerAll(
        descriptors,
        List.of(
            listOverload(
                "LIST_POSITION", List.of(list, any), int64, ScalarImplementation.LIST_POSITION)),
        "LIST_POSITION",
        "LIST_INDEXOF",
        "ARRAY_POSITION",
        "ARRAY_INDEXOF");
    registerAll(
        descriptors,
        List.of(
            listOverload(
                "LIST_CONCAT", List.of(list, list), list, ScalarImplementation.LIST_CONCAT)),
        "LIST_CONCAT",
        "LIST_CAT",
        "ARRAY_CONCAT",
        "ARRAY_CAT");
    registerAll(
        descriptors,
        List.of(
            listOverload(
                "LIST_APPEND", List.of(list, any), list, ScalarImplementation.LIST_APPEND)),
        "LIST_APPEND",
        "ARRAY_APPEND",
        "ARRAY_PUSH_BACK");
    registerAll(
        descriptors,
        List.of(
            listOverload(
                "LIST_PREPEND", List.of(list, any), list, ScalarImplementation.LIST_PREPEND)),
        "LIST_PREPEND",
        "ARRAY_PREPEND",
        "ARRAY_PUSH_FRONT");
    register(
        descriptors,
        new FunctionDescriptor(
            "LIST_REVERSE",
            FunctionKind.SCALAR,
            List.of(
                listOverload(
                    "LIST_REVERSE", List.of(list), any, ScalarImplementation.LIST_REVERSE))));
    // Native list functions over one list's own elements (src/function/list): result types and
    // element-type rules come from the list function binder.
    registerList(
        descriptors,
        "LIST_SORT",
        listOverload("LIST_SORT", List.of(list), list, ScalarImplementation.LIST_SORT),
        listOverload("LIST_SORT", List.of(list, string), list, ScalarImplementation.LIST_SORT),
        listOverload(
            "LIST_SORT", List.of(list, string, string), list, ScalarImplementation.LIST_SORT));
    registerList(
        descriptors,
        "LIST_REVERSE_SORT",
        listOverload(
            "LIST_REVERSE_SORT", List.of(list), list, ScalarImplementation.LIST_REVERSE_SORT),
        listOverload(
            "LIST_REVERSE_SORT",
            List.of(list, string),
            list,
            ScalarImplementation.LIST_REVERSE_SORT));
    registerList(
        descriptors,
        "LIST_SUM",
        listOverload("LIST_SUM", List.of(list), int64, ScalarImplementation.LIST_SUM));
    registerList(
        descriptors,
        "LIST_PRODUCT",
        listOverload("LIST_PRODUCT", List.of(list), int64, ScalarImplementation.LIST_PRODUCT));
    registerList(
        descriptors,
        "LIST_MIN",
        listOverload("LIST_MIN", List.of(list), any, ScalarImplementation.LIST_MIN));
    registerList(
        descriptors,
        "LIST_MAX",
        listOverload("LIST_MAX", List.of(list), any, ScalarImplementation.LIST_MAX));
    registerList(
        descriptors,
        "LIST_DISTINCT",
        listOverload("LIST_DISTINCT", List.of(list), list, ScalarImplementation.LIST_DISTINCT));
    registerList(
        descriptors,
        "LIST_UNIQUE",
        listOverload("LIST_UNIQUE", List.of(list), int64, ScalarImplementation.LIST_UNIQUE));
    registerList(
        descriptors,
        "LIST_ANY_VALUE",
        listOverload("LIST_ANY_VALUE", List.of(list), any, ScalarImplementation.LIST_ANY_VALUE));
    registerList(
        descriptors,
        "LIST_TO_STRING",
        listOverload(
            "LIST_TO_STRING", List.of(string, list), string, ScalarImplementation.LIST_TO_STRING));
    registerList(
        descriptors,
        "LIST_REDUCE",
        listOverload("LIST_REDUCE", List.of(list, any), list, ScalarImplementation.LIST_REDUCE));
    registerList(
        descriptors,
        "LIST_HAS_ALL",
        listOverload(
            "LIST_HAS_ALL",
            List.of(list, list),
            LogicalTypeId.BOOL,
            ScalarImplementation.LIST_HAS_ALL));
    registerList(
        descriptors,
        "LIST_HAS_ANY",
        listOverload(
            "LIST_HAS_ANY",
            List.of(list, list),
            LogicalTypeId.BOOL,
            ScalarImplementation.LIST_HAS_ANY));
    List<FunctionOverload> range = new ArrayList<>();
    for (LogicalTypeId type : INTEGER) {
      ScalarImplementation implementation =
          KERNEL_INTEGERS.contains(type)
              ? ScalarImplementation.RANGE
              : ScalarImplementation.UNIMPLEMENTED;
      range.add(listOverload("RANGE", List.of(type, type), list, implementation));
      range.add(listOverload("RANGE", List.of(type, type, type), list, implementation));
    }
    register(descriptors, new FunctionDescriptor("RANGE", FunctionKind.SCALAR, range));
    register(
        descriptors,
        new FunctionDescriptor(
            "LIST_TRANSFORM",
            FunctionKind.SCALAR,
            List.of(
                listOverload(
                    "LIST_TRANSFORM",
                    List.of(list, any),
                    list,
                    ScalarImplementation.LIST_TRANSFORM))));
    register(
        descriptors,
        new FunctionDescriptor(
            "LIST_FILTER",
            FunctionKind.SCALAR,
            List.of(
                listOverload(
                    "LIST_FILTER", List.of(list, any), list, ScalarImplementation.LIST_FILTER))));
    // Native list quantifiers (src/function/list/list_all.cpp and siblings): the catalog entries
    // are upper-cased, but NONE and SINGLE render by their native function names None and Single.
    String[][] quantifiers = {
      {"ALL", "ALL"}, {"ANY", "ANY"}, {"NONE", "None"}, {"SINGLE", "Single"}
    };
    ScalarImplementation[] implementations = {
      ScalarImplementation.QUANTIFIER_ALL,
      ScalarImplementation.QUANTIFIER_ANY,
      ScalarImplementation.QUANTIFIER_NONE,
      ScalarImplementation.QUANTIFIER_SINGLE
    };
    for (int i = 0; i < quantifiers.length; i++) {
      register(
          descriptors,
          new FunctionDescriptor(
              quantifiers[i][0],
              FunctionKind.SCALAR,
              List.of(
                  listOverload(
                      quantifiers[i][1],
                      List.of(list, any),
                      LogicalTypeId.BOOL,
                      implementations[i]))));
    }
  }

  /**
   * The path functions, from {@code src/function/path} at {@code v0.22.1} in native registration
   * order: {@code NODES}, {@code RELS} with its alias {@code RELATIONSHIPS} (which reuses the
   * {@code RELS} set and so renders as {@code RELS}), {@code PROPERTIES}, {@code IS_TRAIL} and
   * {@code IS_ACYCLIC}. The one-argument {@code PROPERTIES} overloads over {@code NODE}, {@code
   * REL} and {@code STRUCT} are registered unimplemented so matching and mismatch messages stay
   * native; the binder reports them as an unsupported builtin.
   */
  private static void pathFunctions(Map<String, FunctionDescriptor> descriptors) {
    LogicalTypeId path = LogicalTypeId.RECURSIVE_REL;
    register(
        descriptors,
        new FunctionDescriptor(
            "NODES",
            FunctionKind.SCALAR,
            List.of(
                nestedOverload(
                    "NODES", List.of(path), LogicalTypeId.ANY, ScalarImplementation.PATH_NODES))));
    registerAll(
        descriptors,
        List.of(
            nestedOverload(
                "RELS", List.of(path), LogicalTypeId.ANY, ScalarImplementation.PATH_RELS)),
        "RELS",
        "RELATIONSHIPS");
    List<FunctionOverload> properties = new ArrayList<>();
    properties.add(
        nestedOverload(
            "PROPERTIES",
            List.of(LogicalTypeId.LIST, LogicalTypeId.STRING),
            LogicalTypeId.ANY,
            ScalarImplementation.PROPERTIES));
    for (LogicalTypeId input :
        List.of(LogicalTypeId.NODE, LogicalTypeId.REL, LogicalTypeId.STRUCT)) {
      properties.add(
          nestedOverload(
              "PROPERTIES",
              List.of(input),
              LogicalTypeId.STRUCT,
              ScalarImplementation.UNIMPLEMENTED));
    }
    register(descriptors, new FunctionDescriptor("PROPERTIES", FunctionKind.SCALAR, properties));
    register(
        descriptors,
        new FunctionDescriptor(
            "IS_TRAIL",
            FunctionKind.SCALAR,
            List.of(
                nestedOverload(
                    "IS_TRAIL",
                    List.of(path),
                    LogicalTypeId.BOOL,
                    ScalarImplementation.IS_TRAIL))));
    register(
        descriptors,
        new FunctionDescriptor(
            "IS_ACYCLIC",
            FunctionKind.SCALAR,
            List.of(
                nestedOverload(
                    "IS_ACYCLIC",
                    List.of(path),
                    LogicalTypeId.BOOL,
                    ScalarImplementation.IS_ACYCLIC))));
  }

  /**
   * The struct, map and union functions, from {@code src/function/struct}, {@code src/function/map}
   * and {@code src/function/union} at {@code v0.22.1}, in native overload order with native aliases
   * ({@code ELEMENT_AT} reuses {@code MAP_EXTRACT}'s set). {@code STRUCT_EXTRACT} over {@code NODE}
   * and {@code REL} values reads a field of a graph value that is not a pattern variable; pattern
   * properties bind as properties. The complete result and parameter types come from the binder's
   * native bind rules; the IDs here drive matching.
   */
  private static void nestedFunctions(Map<String, FunctionDescriptor> descriptors) {
    LogicalTypeId any = LogicalTypeId.ANY;
    LogicalTypeId string = LogicalTypeId.STRING;
    LogicalTypeId map = LogicalTypeId.MAP;
    LogicalTypeId union = LogicalTypeId.UNION;
    LogicalTypeId list = LogicalTypeId.LIST;
    register(
        descriptors,
        new FunctionDescriptor(
            "STRUCT_PACK",
            FunctionKind.SCALAR,
            List.of(
                nestedOverload(
                    "STRUCT_PACK",
                    List.of(any),
                    LogicalTypeId.STRUCT,
                    ScalarImplementation.STRUCT_PACK))));
    List<FunctionOverload> structExtract = new ArrayList<>();
    for (LogicalTypeId input :
        List.of(LogicalTypeId.STRUCT, LogicalTypeId.NODE, LogicalTypeId.REL)) {
      structExtract.add(
          nestedOverload(
              "STRUCT_EXTRACT", List.of(input, string), any, ScalarImplementation.STRUCT_EXTRACT));
    }
    register(
        descriptors, new FunctionDescriptor("STRUCT_EXTRACT", FunctionKind.SCALAR, structExtract));
    register(
        descriptors,
        new FunctionDescriptor(
            "MAP",
            FunctionKind.SCALAR,
            List.of(
                nestedOverload(
                    "MAP", List.of(list, list), map, ScalarImplementation.MAP_CREATION))));
    registerAll(
        descriptors,
        List.of(
            nestedOverload(
                "MAP_EXTRACT", List.of(map, any), list, ScalarImplementation.MAP_EXTRACT)),
        "MAP_EXTRACT",
        "ELEMENT_AT");
    register(
        descriptors,
        new FunctionDescriptor(
            "MAP_KEYS",
            FunctionKind.SCALAR,
            List.of(
                nestedOverload("MAP_KEYS", List.of(map), list, ScalarImplementation.MAP_KEYS))));
    register(
        descriptors,
        new FunctionDescriptor(
            "MAP_VALUES",
            FunctionKind.SCALAR,
            List.of(
                nestedOverload(
                    "MAP_VALUES", List.of(map), list, ScalarImplementation.MAP_VALUES))));
    register(
        descriptors,
        new FunctionDescriptor(
            "UNION_VALUE",
            FunctionKind.SCALAR,
            List.of(
                nestedOverload(
                    "UNION_VALUE", List.of(any), union, ScalarImplementation.UNION_VALUE))));
    register(
        descriptors,
        new FunctionDescriptor(
            "UNION_TAG",
            FunctionKind.SCALAR,
            List.of(
                nestedOverload(
                    "UNION_TAG", List.of(union), string, ScalarImplementation.UNION_TAG))));
    register(
        descriptors,
        new FunctionDescriptor(
            "UNION_EXTRACT",
            FunctionKind.SCALAR,
            List.of(
                nestedOverload(
                    "UNION_EXTRACT",
                    List.of(union, string),
                    any,
                    ScalarImplementation.UNION_EXTRACT))));
  }

  /**
   * A struct, map or union function overload: {@code STRUCT_PACK} and {@code UNION_VALUE} never
   * return null and keep null arguments as null fields or members, every other one propagates a
   * null operand; map creation can fail on unaligned lists.
   */
  private static FunctionOverload nestedOverload(
      String name,
      List<LogicalTypeId> parameters,
      LogicalTypeId returnType,
      ScalarImplementation implementation) {
    NullRule nullRule =
        implementation == ScalarImplementation.STRUCT_PACK
                || implementation == ScalarImplementation.UNION_VALUE
            ? NullRule.NEVER_NULL
            : NullRule.PROPAGATE;
    return scalar(
        name,
        parameters,
        returnType,
        nullRule,
        implementation == ScalarImplementation.MAP_CREATION
            ? ErrorBehavior.RUNTIME
            : ErrorBehavior.NEVER,
        implementation,
        implementation.isNested() ? VectorCapability.STRUCTURAL : VectorCapability.SCALAR_ONLY);
  }

  /**
   * A list function overload. Every implemented one propagates top-level nulls except {@code
   * LIST_CREATION} and {@code ARRAY_VALUE}, which keep null elements and never return null; the
   * extraction, slice, and range kernels can fail on a value.
   */
  private static final Set<ScalarImplementation> FALLIBLE_LIST_FUNCTIONS =
      EnumSet.of(
          ScalarImplementation.LIST_EXTRACT,
          ScalarImplementation.RANGE,
          ScalarImplementation.LIST_TO_STRING,
          ScalarImplementation.LIST_SUM,
          ScalarImplementation.LIST_PRODUCT,
          ScalarImplementation.LIST_REDUCE);

  private static FunctionOverload listOverload(
      String name,
      List<LogicalTypeId> parameters,
      LogicalTypeId returnType,
      ScalarImplementation implementation) {
    NullRule nullRule =
        implementation == ScalarImplementation.LIST_CREATION
                || implementation == ScalarImplementation.ARRAY_VALUE
            ? NullRule.NEVER_NULL
            : NullRule.PROPAGATE;
    // Sort-order texts are checked per row, an integer sum or product overflows, a join can pass
    // the string limit, and a reduce fails on an empty list.
    boolean fallible =
        FALLIBLE_LIST_FUNCTIONS.contains(implementation)
            || ((implementation == ScalarImplementation.LIST_SORT
                    || implementation == ScalarImplementation.LIST_REVERSE_SORT)
                && parameters.size() > 1);
    ErrorBehavior errors = fallible ? ErrorBehavior.RUNTIME : ErrorBehavior.NEVER;
    return scalar(
        name,
        parameters,
        returnType,
        nullRule,
        errors,
        implementation,
        implementation.isList() ? VectorCapability.STRUCTURAL : VectorCapability.SCALAR_ONLY);
  }

  /** Registers one native function set under its entry name and each alias name. */
  private static void registerAll(
      Map<String, FunctionDescriptor> descriptors, List<FunctionOverload> set, String... names) {
    for (String name : names) {
      register(descriptors, new FunctionDescriptor(name, FunctionKind.SCALAR, set));
    }
  }

  /** One string function under each of {@code names}, its native name first. */
  /** One one-argument overload under each of {@code names}, as {@link #registerString}. */
  private static void registerTyped(
      Map<String, FunctionDescriptor> descriptors,
      List<String> names,
      LogicalTypeId parameter,
      LogicalTypeId returnType,
      ErrorBehavior errorBehavior,
      ScalarImplementation implementation) {
    registerString(
        descriptors,
        names,
        List.of(parameter),
        returnType,
        errorBehavior,
        implementation,
        VectorCapability.STRUCTURAL);
  }

  private static void registerString(
      Map<String, FunctionDescriptor> descriptors,
      List<String> names,
      List<LogicalTypeId> parameters,
      LogicalTypeId returnType,
      ErrorBehavior errorBehavior,
      ScalarImplementation implementation,
      VectorCapability capability) {
    FunctionOverload overload =
        scalar(
            names.getFirst(),
            parameters,
            returnType,
            NullRule.PROPAGATE,
            errorBehavior,
            implementation,
            capability);
    for (String name : names) {
      register(descriptors, new FunctionDescriptor(name, FunctionKind.SCALAR, List.of(overload)));
    }
  }

  /** A regex function: one overload per parameter list, in native's order. */
  private static void registerRegex(
      Map<String, FunctionDescriptor> descriptors,
      String name,
      List<List<LogicalTypeId>> parameterLists,
      LogicalTypeId returnType,
      ErrorBehavior errorBehavior,
      ScalarImplementation implementation) {
    List<FunctionOverload> overloads = new ArrayList<>();
    for (List<LogicalTypeId> parameters : parameterLists) {
      overloads.add(
          scalar(
              name,
              parameters,
              returnType,
              NullRule.PROPAGATE,
              errorBehavior,
              implementation,
              VectorCapability.STRUCTURAL));
    }
    register(descriptors, new FunctionDescriptor(name, FunctionKind.SCALAR, overloads));
  }

  private static FunctionOverload scalar(
      String name,
      List<LogicalTypeId> parameters,
      LogicalTypeId returnType,
      NullRule nullRule,
      ErrorBehavior errorBehavior,
      ScalarImplementation implementation,
      VectorCapability capability) {
    return new FunctionOverload(
        name,
        parameters,
        returnType,
        false,
        nullRule,
        Determinism.DETERMINISTIC,
        SideEffect.NONE,
        errorBehavior,
        implementation,
        capability,
        FunctionOverload.CODEGEN_ABI_VERSION);
  }

  /**
   * Native {@code appendSumOrAvgFuncs} over {@code getNumericalLogicalTypeIDs}: a signed integer
   * sums to {@code INT128}, an unsigned one to {@code UINT128}, a floating-point one to {@code
   * DOUBLE}, and {@code AVG} always returns {@code DOUBLE}. Both are implemented over every integer
   * type, the 128-bit ones included, and the floating types.
   */
  private static void sumOrAvg(
      Map<String, FunctionDescriptor> descriptors,
      String name,
      ScalarImplementation implementation) {
    List<FunctionOverload> overloads = new ArrayList<>();
    for (LogicalTypeId type : NUMERICAL) {
      LogicalTypeId result =
          implementation == ScalarImplementation.AVG
                  || type == LogicalTypeId.DOUBLE
                  || type == LogicalTypeId.FLOAT
              ? LogicalTypeId.DOUBLE
              : UNSIGNED.contains(type) ? LogicalTypeId.UINT128 : LogicalTypeId.INT128;
      for (boolean distinct : new boolean[] {true, false}) {
        overloads.add(
            aggregate(
                name,
                List.of(type),
                result,
                distinct,
                implementedSumOrAvg(implementation, type)
                    ? implementation
                    : ScalarImplementation.UNIMPLEMENTED));
      }
    }
    decimalAggregate(overloads, name, implementation);
    register(descriptors, new FunctionDescriptor(name, FunctionKind.AGGREGATE, overloads));
  }

  private static boolean implementedSumOrAvg(
      ScalarImplementation implementation, LogicalTypeId type) {
    return isFloating(type) || KERNEL_INTEGERS.contains(type) || WIDE_INTEGERS.contains(type);
  }

  /**
   * Native {@code CastTo<T>Function::getFunctionSet} for every integer and floating target: one
   * overload per numerical source type in {@code getNumericalLogicalTypeIDs} order, then {@code
   * STRING}, returning the target. The overloads between the integer, 128-bit and floating types
   * are implemented by the target's cast; every other source stays unimplemented. The internal
   * {@code CAST} descriptor holds the same implemented overloads under native's {@code CAST} name,
   * for {@code CAST(x AS T)} and for the binder's implicit casts, and the casts to, from and
   * between decimals, which native has under {@code CAST} only.
   */
  private static void integerCasts(Map<String, FunctionDescriptor> descriptors) {
    List<FunctionOverload> cast = new ArrayList<>();
    for (Map.Entry<String, LogicalTypeId> function : NUMERIC_CAST_FUNCTIONS) {
      String name = function.getKey();
      LogicalTypeId target = function.getValue();
      List<FunctionOverload> overloads = new ArrayList<>();
      List<LogicalTypeId> sources = new ArrayList<>(NUMERICAL);
      sources.add(LogicalTypeId.STRING);
      for (LogicalTypeId source : sources) {
        if (KERNEL_INTEGERS.contains(source)
            || WIDE_INTEGERS.contains(source)
            || isFloating(source)) {
          overloads.add(integerCast(name, source, target));
          // The binder drops a CAST to the argument's own type, as native does.
          if (source != target) {
            cast.add(integerCast("CAST", source, target));
          }
        } else if (source == LogicalTypeId.STRING) {
          overloads.add(textCast(name, target, castImplementation(target)));
          cast.add(textCast("CAST", target, castImplementation(target)));
        } else {
          overloads.add(unimplemented(name, List.of(source), target));
        }
      }
      register(descriptors, new FunctionDescriptor(name, FunctionKind.SCALAR, overloads));
    }
    // The decimal casts. A decimal target's precision and scale come from the cast's
    // type, so one overload per source serves every DECIMAL(p, s).
    for (LogicalTypeId type : NUMERICAL) {
      cast.add(decimalCast(type, LogicalTypeId.DECIMAL));
      cast.add(decimalCast(LogicalTypeId.DECIMAL, type));
    }
    cast.add(decimalCast(LogicalTypeId.DECIMAL, LogicalTypeId.DECIMAL));
    cast.add(textCast("CAST", LogicalTypeId.DECIMAL, ScalarImplementation.CAST_TO_DECIMAL));
    cast.add(textCast("CAST", LogicalTypeId.BOOL, ScalarImplementation.CAST_TO_BOOL));
    register(
        descriptors,
        new FunctionDescriptor(
            "TO_BOOL",
            FunctionKind.SCALAR,
            List.of(textCast("TO_BOOL", LogicalTypeId.BOOL, ScalarImplementation.CAST_TO_BOOL))));
    // The casts between two different types among DATE and the timestamp types.
    for (LogicalTypeId source : TEMPORAL) {
      for (LogicalTypeId target : TEMPORAL) {
        if (source != target) {
          cast.add(
              scalar(
                  "CAST",
                  List.of(source),
                  target,
                  NullRule.PROPAGATE,
                  temporalCastFails(source, target) ? ErrorBehavior.OVERFLOW : ErrorBehavior.NEVER,
                  temporalCastImplementation(target),
                  VectorCapability.PRIMITIVE_LANES));
        }
      }
    }
    register(descriptors, new FunctionDescriptor("CAST", FunctionKind.SCALAR, cast));
  }

  /**
   * The cast implementation of {@code DATE} or a timestamp {@code target}.
   *
   * @throws IllegalArgumentException for any other type
   */
  public static ScalarImplementation temporalCastImplementation(LogicalTypeId target) {
    if (target == LogicalTypeId.DATE) {
      return ScalarImplementation.CAST_TO_DATE;
    }
    if (target == LogicalTypeId.TIMESTAMP) {
      return ScalarImplementation.CAST_TO_TIMESTAMP;
    }
    if (target == LogicalTypeId.TIMESTAMP_SEC) {
      return ScalarImplementation.CAST_TO_TIMESTAMP_SEC;
    }
    if (target == LogicalTypeId.TIMESTAMP_MS) {
      return ScalarImplementation.CAST_TO_TIMESTAMP_MS;
    }
    if (target == LogicalTypeId.TIMESTAMP_NS) {
      return ScalarImplementation.CAST_TO_TIMESTAMP_NS;
    }
    if (target == LogicalTypeId.TIMESTAMP_TZ) {
      return ScalarImplementation.CAST_TO_TIMESTAMP_TZ;
    }
    throw new IllegalArgumentException(target + " is not a temporal cast target");
  }

  /**
   * Whether the cast from {@code source} to {@code target} among {@code DATE} and the timestamp
   * types can fail: every cast goes through µs, so it can when it multiplies, from {@code DATE},
   * {@code TIMESTAMP_SEC} or {@code TIMESTAMP_MS} to µs, or from µs to {@code TIMESTAMP_NS}. Native
   * wraps these multiplications; Ladybug4j fails them.
   */
  public static boolean temporalCastFails(LogicalTypeId source, LogicalTypeId target) {
    return source == LogicalTypeId.DATE
        || source == LogicalTypeId.TIMESTAMP_SEC
        || source == LogicalTypeId.TIMESTAMP_MS
        || (target == LogicalTypeId.TIMESTAMP_NS
            && (source == LogicalTypeId.TIMESTAMP || source == LogicalTypeId.TIMESTAMP_TZ));
  }

  /** Whether {@code type} is {@code DATE} or one of the five timestamp types. */
  public static boolean isTemporal(LogicalTypeId type) {
    return TEMPORAL.contains(type);
  }

  /**
   * A cast to, from or between decimals. Only a cast from a decimal to {@code DOUBLE}, {@code
   * FLOAT} or {@code INT128} never fails.
   */
  private static FunctionOverload decimalCast(LogicalTypeId source, LogicalTypeId target) {
    boolean fails =
        target == LogicalTypeId.DECIMAL || !(isFloating(target) || target == LogicalTypeId.INT128);
    return scalar(
        "CAST",
        List.of(source),
        target,
        NullRule.PROPAGATE,
        fails ? ErrorBehavior.OVERFLOW : ErrorBehavior.NEVER,
        target == LogicalTypeId.DECIMAL
            ? ScalarImplementation.CAST_TO_DECIMAL
            : castImplementation(target),
        VectorCapability.PRIMITIVE_LANES);
  }

  /** The cast overload of {@code source} to the integer {@code target}. */
  /**
   * Native's cast of a {@code STRING} to {@code target} under {@code name}: it fails on text the
   * target's parser rejects.
   */
  private static FunctionOverload textCast(
      String name, LogicalTypeId target, ScalarImplementation implementation) {
    return scalar(
        name,
        List.of(LogicalTypeId.STRING),
        target,
        NullRule.PROPAGATE,
        ErrorBehavior.CONVERSION,
        implementation,
        VectorCapability.SCALAR_ONLY);
  }

  private static FunctionOverload integerCast(
      String name, LogicalTypeId source, LogicalTypeId target) {
    return scalar(
        name,
        List.of(source),
        target,
        NullRule.PROPAGATE,
        castFails(source, target) ? ErrorBehavior.OVERFLOW : ErrorBehavior.NEVER,
        castImplementation(target),
        VectorCapability.PRIMITIVE_LANES);
  }

  /**
   * Whether a cast can fail: floating to integer always can; a cast into a floating type never
   * fails; an integer cast can when the target range is narrower.
   */
  private static boolean castFails(LogicalTypeId source, LogicalTypeId target) {
    if (isFloating(target)) {
      return false;
    }
    return isFloating(source) || !IntegerRanges.contains(target, source);
  }

  /** Whether {@code type} is {@code FLOAT} or {@code DOUBLE}. */
  public static boolean isFloating(LogicalTypeId type) {
    return type == LogicalTypeId.DOUBLE || type == LogicalTypeId.FLOAT;
  }

  /**
   * Whether {@code type} is an integer type with kernels: {@code INT8} to {@code UINT64}, or {@code
   * SERIAL}.
   */
  public static boolean isKernelInteger(LogicalTypeId type) {
    return KERNEL_INTEGERS.contains(type);
  }

  /** Whether {@code name} is one of native's {@code TO_<integer>} or floating cast functions. */
  public static boolean isNumericCastFunction(String name) {
    for (Map.Entry<String, LogicalTypeId> function : NUMERIC_CAST_FUNCTIONS) {
      if (function.getKey().equals(name)) {
        return true;
      }
    }
    return false;
  }

  /**
   * The internal {@code CAST} overload from one numeric type to another, or between two of {@code
   * DATE} and the timestamp types, for {@code CAST(x AS T)} and the binder's implicit casts; empty
   * for a same-type pair or a pair without a cast.
   */
  public Optional<FunctionOverload> integerCast(LogicalTypeId source, LogicalTypeId target) {
    return lookup("CAST")
        .flatMap(
            cast ->
                cast.overloads().stream()
                    .filter(
                        overload ->
                            overload.parameterTypes().equals(List.of(source))
                                && overload.returnType() == target)
                    .findFirst());
  }

  /** The cast implementation of an integer target; a {@code SERIAL} target is the INT64 cast. */
  public static ScalarImplementation castImplementation(LogicalTypeId target) {
    return switch (target.physicalType()) {
      case INT64 -> ScalarImplementation.CAST_TO_INT64;
      case INT32 -> ScalarImplementation.CAST_TO_INT32;
      case INT16 -> ScalarImplementation.CAST_TO_INT16;
      case INT8 -> ScalarImplementation.CAST_TO_INT8;
      case UINT64 -> ScalarImplementation.CAST_TO_UINT64;
      case UINT32 -> ScalarImplementation.CAST_TO_UINT32;
      case UINT16 -> ScalarImplementation.CAST_TO_UINT16;
      case UINT8 -> ScalarImplementation.CAST_TO_UINT8;
      case DOUBLE -> ScalarImplementation.CAST_TO_DOUBLE;
      case FLOAT -> ScalarImplementation.CAST_TO_FLOAT;
      case INT128 -> ScalarImplementation.CAST_TO_INT128;
      case UINT128 -> ScalarImplementation.CAST_TO_UINT128;
      case ANY,
          BOOL,
          INTERVAL,
          INTERNAL_ID,
          ALP_EXCEPTION_FLOAT,
          ALP_EXCEPTION_DOUBLE,
          STRING,
          JSON,
          LIST,
          ARRAY,
          STRUCT,
          POINTER ->
          throw new IllegalArgumentException(target + " is not a numeric cast target");
    };
  }

  /**
   * Native {@code getMinMaxFunction} over {@code getAllValidComparableLogicalTypes}: the result
   * type is the argument type. Only the {@code QUERY} types except {@code INTERNAL_ID}, which
   * native does not order, are implemented.
   */
  private static void minOrMax(
      Map<String, FunctionDescriptor> descriptors,
      String name,
      ScalarImplementation implementation) {
    List<FunctionOverload> overloads = new ArrayList<>();
    for (LogicalTypeId type : COMPARABLE) {
      for (boolean distinct : new boolean[] {true, false}) {
        overloads.add(
            aggregate(
                name,
                List.of(type),
                type,
                distinct,
                type.support() == TypeSupport.QUERY
                    ? implementation
                    : ScalarImplementation.UNIMPLEMENTED));
      }
    }
    decimalAggregate(overloads, name, implementation);
    register(descriptors, new FunctionDescriptor(name, FunctionKind.AGGREGATE, overloads));
  }

  /**
   * Beyond native, whose aggregate overload lists leave {@code DECIMAL} out: {@code SUM}, {@code
   * AVG}, {@code MIN} or {@code MAX} over a decimal, distinct or not, appended after native's
   * overloads so a mismatch message lists them last. The overload returns the {@code DECIMAL}
   * placeholder; the bound aggregate derives its type from the argument ({@code
   * AggregateKind.decimalResult}).
   */
  private static void decimalAggregate(
      List<FunctionOverload> overloads, String name, ScalarImplementation implementation) {
    for (boolean distinct : new boolean[] {true, false}) {
      overloads.add(
          aggregate(
              name,
              List.of(LogicalTypeId.DECIMAL),
              LogicalTypeId.DECIMAL,
              distinct,
              implementation));
    }
  }

  /**
   * Native {@code CollectFunction}: one overload over any argument type returning {@code
   * LIST(argument)}, distinct or not; the binder types the list from the argument. Implemented over
   * the scalar types whose values the collect state stores (Booleans, integers, floating values,
   * dates, timestamps, intervals, strings, blobs and UUIDs), and over a decimal, which the valid
   * type IDs leave out, appended last; graph, nested and JSON arguments stay unimplemented.
   */
  private static void collect(Map<String, FunctionDescriptor> descriptors) {
    List<FunctionOverload> overloads = new ArrayList<>();
    for (LogicalTypeId type : LogicalTypeUtils.ALL_VALID) {
      for (boolean distinct : new boolean[] {true, false}) {
        overloads.add(
            aggregate(
                "COLLECT",
                List.of(type),
                LogicalTypeId.LIST,
                distinct,
                collectsValues(type, distinct)
                    ? ScalarImplementation.COLLECT
                    : ScalarImplementation.UNIMPLEMENTED));
      }
    }
    // Native's ANY overload takes a decimal too; the valid type IDs leave DECIMAL out.
    for (boolean distinct : new boolean[] {true, false}) {
      overloads.add(
          aggregate(
              "COLLECT",
              List.of(LogicalTypeId.DECIMAL),
              LogicalTypeId.LIST,
              distinct,
              ScalarImplementation.COLLECT));
    }
    register(descriptors, new FunctionDescriptor("COLLECT", FunctionKind.AGGREGATE, overloads));
  }

  /**
   * Whether {@code COLLECT} over {@code type} is implemented: scalar values, nodes, relationships,
   * structs and lists. A {@code DISTINCT} collection of nested values is implemented for nodes and
   * relationships only, which are distinct by their internal ID.
   */
  private static boolean collectsValues(LogicalTypeId type, boolean distinct) {
    return switch (type) {
      case NODE, REL -> true;
      case STRUCT, LIST -> !distinct;
      case BOOL,
          INT8,
          INT16,
          INT32,
          INT64,
          INT128,
          UINT8,
          UINT16,
          UINT32,
          UINT64,
          UINT128,
          SERIAL,
          FLOAT,
          DOUBLE,
          DATE,
          TIMESTAMP,
          TIMESTAMP_SEC,
          TIMESTAMP_MS,
          TIMESTAMP_NS,
          TIMESTAMP_TZ,
          INTERVAL,
          STRING,
          BLOB,
          UUID ->
          true;
      case ANY, RECURSIVE_REL, DECIMAL, INTERNAL_ID, ARRAY, MAP, UNION, POINTER, JSON -> false;
    };
  }

  private static FunctionOverload aggregate(
      String name,
      List<LogicalTypeId> parameters,
      LogicalTypeId returnType,
      boolean distinct,
      ScalarImplementation implementation) {
    return new FunctionOverload(
        name,
        parameters,
        returnType,
        distinct,
        NullRule.IGNORE_NULLS,
        Determinism.DETERMINISTIC,
        SideEffect.NONE,
        implementation == ScalarImplementation.SUM ? ErrorBehavior.OVERFLOW : ErrorBehavior.NEVER,
        implementation,
        VectorCapability.SCALAR_ONLY,
        FunctionOverload.CODEGEN_ABI_VERSION);
  }

  private static void register(
      Map<String, FunctionDescriptor> descriptors, FunctionDescriptor descriptor) {
    if (descriptors.putIfAbsent(descriptor.name(), descriptor) != null) {
      throw new IllegalStateException("duplicate function " + descriptor.name());
    }
  }

  private static Map<String, String> readNativeEntryKinds() {
    Map<String, String> kinds = new LinkedHashMap<>();
    try (InputStream stream = FunctionRegistry.class.getResourceAsStream(NATIVE_NAMES)) {
      if (stream == null) {
        throw new IllegalStateException("missing resource " + NATIVE_NAMES);
      }
      BufferedReader reader =
          new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8));
      for (String line = reader.readLine(); line != null; line = reader.readLine()) {
        if (line.isEmpty() || line.startsWith("#")) {
          continue;
        }
        String[] fields = line.split(" ");
        if (fields.length != 2 || kinds.put(fields[0], fields[1]) != null) {
          throw new IllegalStateException("malformed native function name line: " + line);
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return Map.copyOf(kinds);
  }
}
