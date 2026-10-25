package io.github.semyonsinchenko.ladybug4j.function;

import io.github.semyonsinchenko.ladybug4j.common.types.LogicalTypeId;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The immutable built-in function registry: the benchmark subset of Ladybug {@code v0.21.1}
 * functions and operators, plus the native catalog name list that separates a natively known but
 * unimplemented function from one that does not exist (design D4).
 *
 * <p>Registered descriptors: the six comparisons, {@code AND}, {@code IS_NOT_NULL}, {@code
 * CONTAINS}, {@code TO_DATE} and its alias {@code DATE}, {@code COUNT}, and {@code COUNT_STAR}.
 * Comparisons and {@code COUNT} register every native overload in native order so matching and
 * mismatch messages agree with native; overloads over types outside the benchmark set carry {@link
 * ScalarImplementation#UNIMPLEMENTED}. {@code AND} and {@code IS_NOT_NULL} are expression operators
 * natively, not catalog functions, so they never resolve by function-call name.
 *
 * <p>Lifetime: immutable configuration built once ({@code IMMUTABLE_PLAN}); safe to share.
 */
public final class FunctionRegistry {

  /**
   * Bumped by any change to registered descriptors, overloads, metadata, or the native name list;
   * {@code FunctionRegistryTest} pins it next to a fingerprint of that content.
   */
  public static final String VERSION = "ladybug4j-functions-v0.21.1-stage12-1";

  private static final String NATIVE_NAMES = "native-function-names-v0.21.1.txt";

  /**
   * The logical types Ladybug4j evaluates. Overloads over other types stay registered (native
   * matching and mismatch messages need them) but are unimplemented, and the binder rejects
   * operations over them as unsupported.
   */
  public static final Set<LogicalTypeId> BENCHMARK_TYPES =
      Set.of(
          LogicalTypeId.INTERNAL_ID,
          LogicalTypeId.BOOL,
          LogicalTypeId.INT64,
          LogicalTypeId.STRING,
          LogicalTypeId.DATE);

  private final Map<String, FunctionDescriptor> descriptors;
  private final Map<String, String> nativeEntryKinds;

  private FunctionRegistry(
      Map<String, FunctionDescriptor> descriptors, Map<String, String> nativeEntryKinds) {
    this.descriptors = descriptors;
    this.nativeEntryKinds = nativeEntryKinds;
  }

  /** The built-in registry; every call builds an equal, independent instance. */
  public static FunctionRegistry builtIn() {
    Map<String, FunctionDescriptor> descriptors = new LinkedHashMap<>();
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
    List<FunctionOverload> count = new ArrayList<>();
    for (LogicalTypeId type : LogicalTypeId.ALL_VALID) {
      // Native COUNT counts a node or rel argument by its internal ID (paramRewriteFunc).
      boolean implemented =
          BENCHMARK_TYPES.contains(type) || type == LogicalTypeId.NODE || type == LogicalTypeId.REL;
      for (boolean distinct : new boolean[] {true, false}) {
        count.add(aggregate("COUNT", List.of(type), distinct, implemented));
      }
    }
    register(descriptors, new FunctionDescriptor("COUNT", FunctionKind.AGGREGATE, count));
    register(
        descriptors,
        new FunctionDescriptor(
            "COUNT_STAR",
            FunctionKind.AGGREGATE,
            List.of(aggregate("COUNT_STAR", List.of(), false, true))));
    return new FunctionRegistry(Map.copyOf(descriptors), readNativeEntryKinds());
  }

  /** The registry version recorded by bound statements. */
  public String version() {
    return VERSION;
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

  /**
   * The native catalog entry kind ({@code SCALAR_FUNCTION_ENTRY}, {@code TABLE_FUNCTION_ENTRY},
   * ...) of a built-in function name at {@code v0.21.1}, or empty when native has no such function.
   */
  public Optional<String> nativeEntryKind(String name) {
    return Optional.ofNullable(nativeEntryKinds.get(upper(name)));
  }

  /** Table functions are a placeholder: always fails with {@code LBJ-function-table-functions}. */
  public FunctionDescriptor tableFunction(String name) {
    throw TableFunctions.reject(upper(name));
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

  private static void comparison(
      Map<String, FunctionDescriptor> descriptors, String name, ScalarImplementation operator) {
    List<FunctionOverload> overloads = new ArrayList<>();
    for (LogicalTypeId type : LogicalTypeId.ALL_VALID) {
      boolean implemented = BENCHMARK_TYPES.contains(type);
      VectorCapability capability =
          !implemented
              ? VectorCapability.SCALAR_ONLY
              : type == LogicalTypeId.STRING
                  ? VectorCapability.BYTE_STRING_KERNEL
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
    overloads.add(
        scalar(
            name,
            List.of(LogicalTypeId.DECIMAL, LogicalTypeId.DECIMAL),
            LogicalTypeId.BOOL,
            NullRule.PROPAGATE,
            ErrorBehavior.NEVER,
            ScalarImplementation.UNIMPLEMENTED,
            VectorCapability.SCALAR_ONLY));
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

  private static FunctionOverload aggregate(
      String name, List<LogicalTypeId> parameters, boolean distinct, boolean implemented) {
    return new FunctionOverload(
        name,
        parameters,
        LogicalTypeId.INT64,
        distinct,
        NullRule.IGNORE_NULLS,
        Determinism.DETERMINISTIC,
        SideEffect.NONE,
        ErrorBehavior.NEVER,
        implemented ? ScalarImplementation.AGGREGATE : ScalarImplementation.UNIMPLEMENTED,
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
