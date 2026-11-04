package io.github.semyonsinchenko.ladybug4j.function;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The fixed table of every implemented kernel's {@link KernelDescriptor}, built once at class
 * initialization: the six comparisons over {@code BOOL}, {@code INT64}, {@code DATE} ({@code
 * INT32}), {@code STRING}, and {@code INTERNAL_ID}; {@code AND}; {@code IS_NOT_NULL}; {@code
 * CONTAINS}; string-to-date conversion; and the aggregate inputs of {@code COUNT} and {@code
 * COUNT_STAR}, {@code SUM} and {@code AVG} over {@code INT64}, and {@code MIN} and {@code MAX} over
 * {@code BOOL}, {@code INT64}, {@code DATE} ({@code INT32}), and {@code STRING}.
 *
 * <p>Lifetime: immutable registry metadata ({@code IMMUTABLE_PLAN}); safe to share.
 */
public final class KernelDescriptors {

  private static final List<KernelDescriptor> ALL = build();

  private KernelDescriptors() {}

  /** Every descriptor in table order. */
  public static List<KernelDescriptor> all() {
    return ALL;
  }

  /**
   * The descriptor of {@code implementation} over {@code inputTypes}: the exact match, else a
   * descriptor of the same arity whose inputs are all {@link PhysicalTypeId#ANY}.
   */
  public static Optional<KernelDescriptor> lookup(
      ScalarImplementation implementation, List<PhysicalTypeId> inputTypes) {
    KernelDescriptor wildcard = null;
    for (KernelDescriptor descriptor : ALL) {
      if (descriptor.implementation() != implementation
          || descriptor.inputTypes().size() != inputTypes.size()) {
        continue;
      }
      if (descriptor.inputTypes().equals(inputTypes)) {
        return Optional.of(descriptor);
      }
      if (allAny(descriptor.inputTypes())) {
        wildcard = descriptor;
      }
    }
    return Optional.ofNullable(wildcard);
  }

  /**
   * The descriptor of an overload's physical parameter types. {@code COUNT} over a node or rel
   * counts its internal ID, as native {@code CountFunction::paramRewriteFunc} rewrites it.
   */
  public static Optional<KernelDescriptor> forOverload(FunctionOverload overload) {
    List<PhysicalTypeId> types = new ArrayList<>();
    for (LogicalTypeId parameter : overload.parameterTypes()) {
      boolean countedById =
          overload.scalarImplementation() == ScalarImplementation.COUNT
              && (parameter == LogicalTypeId.NODE || parameter == LogicalTypeId.REL);
      types.add(countedById ? PhysicalTypeId.INTERNAL_ID : parameter.physicalType());
    }
    return lookup(overload.scalarImplementation(), types);
  }

  private static boolean allAny(List<PhysicalTypeId> types) {
    for (PhysicalTypeId type : types) {
      if (type != PhysicalTypeId.ANY) {
        return false;
      }
    }
    return true;
  }

  private static List<KernelDescriptor> build() {
    List<KernelDescriptor> table = new ArrayList<>();
    List<ScalarImplementation> comparisons =
        List.of(
            ScalarImplementation.EQUALS,
            ScalarImplementation.NOT_EQUALS,
            ScalarImplementation.LESS_THAN,
            ScalarImplementation.LESS_THAN_EQUALS,
            ScalarImplementation.GREATER_THAN,
            ScalarImplementation.GREATER_THAN_EQUALS);
    List<PhysicalTypeId> comparedTypes =
        List.of(
            PhysicalTypeId.BOOL,
            PhysicalTypeId.INT64,
            PhysicalTypeId.INT32,
            PhysicalTypeId.STRING,
            PhysicalTypeId.INTERNAL_ID);
    for (ScalarImplementation comparison : comparisons) {
      for (PhysicalTypeId type : comparedTypes) {
        boolean string = type == PhysicalTypeId.STRING;
        table.add(
            descriptor(
                comparison,
                comparisonDefinition(comparison, type),
                List.of(type, type),
                PhysicalTypeId.BOOL,
                NullRule.PROPAGATE,
                ErrorBehavior.NEVER,
                string ? VectorCapability.BYTE_STRING_KERNEL : VectorCapability.PRIMITIVE_LANES,
                string ? 4 : 1,
                "src/include/function/comparison/comparison_functions.h"));
      }
    }
    table.add(
        descriptor(
            ScalarImplementation.AND,
            new KernelMethod("BooleanDefinitions", "and"),
            List.of(PhysicalTypeId.BOOL, PhysicalTypeId.BOOL),
            PhysicalTypeId.BOOL,
            NullRule.THREE_VALUED_AND,
            ErrorBehavior.NEVER,
            VectorCapability.PRIMITIVE_LANES,
            1,
            "src/include/function/boolean/boolean_functions.h"));
    table.add(
        descriptor(
            ScalarImplementation.IS_NOT_NULL,
            new KernelMethod("NullDefinitions", "isNotNull"),
            List.of(PhysicalTypeId.ANY),
            PhysicalTypeId.BOOL,
            NullRule.NEVER_NULL_INPUT_SENSITIVE,
            ErrorBehavior.NEVER,
            VectorCapability.PRIMITIVE_LANES,
            1,
            "src/include/function/null/null_functions.h"));
    table.add(
        descriptor(
            ScalarImplementation.CONTAINS,
            new KernelMethod("StringDefinitions", "contains"),
            List.of(PhysicalTypeId.STRING, PhysicalTypeId.STRING),
            PhysicalTypeId.BOOL,
            NullRule.PROPAGATE,
            ErrorBehavior.NEVER,
            VectorCapability.BYTE_STRING_KERNEL,
            4,
            "src/include/function/string/functions/find_function.h"));
    table.add(
        descriptor(
            ScalarImplementation.TO_DATE,
            new KernelMethod("DateDefinitions", "toDate"),
            List.of(PhysicalTypeId.STRING),
            PhysicalTypeId.INT32,
            NullRule.PROPAGATE,
            ErrorBehavior.CONVERSION,
            VectorCapability.SCALAR_ONLY,
            16,
            "src/common/types/date_t.cpp"));
    for (PhysicalTypeId type : comparedTypes) {
      table.add(
          aggregate(ScalarImplementation.COUNT, List.of(type), PhysicalTypeId.INT64, "count"));
    }
    table.add(aggregate(ScalarImplementation.COUNT, List.of(), PhysicalTypeId.INT64, "count_star"));
    table.add(
        aggregate(
            ScalarImplementation.SUM, List.of(PhysicalTypeId.INT64), PhysicalTypeId.INT128, "sum"));
    table.add(
        aggregate(
            ScalarImplementation.AVG, List.of(PhysicalTypeId.INT64), PhysicalTypeId.DOUBLE, "avg"));
    for (ScalarImplementation minOrMax :
        List.of(ScalarImplementation.MIN, ScalarImplementation.MAX)) {
      for (PhysicalTypeId type :
          List.of(
              PhysicalTypeId.BOOL,
              PhysicalTypeId.INT64,
              PhysicalTypeId.INT32,
              PhysicalTypeId.STRING)) {
        table.add(aggregate(minOrMax, List.of(type), type, "min_max"));
      }
    }
    return List.copyOf(table);
  }

  /**
   * The update kernels of {@code function.aggregate} for one aggregate and argument type; {@code
   * SUM} can overflow.
   */
  private static KernelDescriptor aggregate(
      ScalarImplementation implementation,
      List<PhysicalTypeId> inputTypes,
      PhysicalTypeId outputType,
      String nativeFile) {
    return descriptor(
        implementation,
        KernelMethod.NONE,
        inputTypes,
        outputType,
        NullRule.IGNORE_NULLS,
        implementation == ScalarImplementation.SUM ? ErrorBehavior.OVERFLOW : ErrorBehavior.NEVER,
        VectorCapability.SCALAR_ONLY,
        1,
        "src/function/aggregate/" + nativeFile + ".cpp");
  }

  private static KernelDescriptor descriptor(
      ScalarImplementation implementation,
      KernelMethod definition,
      List<PhysicalTypeId> inputTypes,
      PhysicalTypeId outputType,
      NullRule nullRule,
      ErrorBehavior errorBehavior,
      VectorCapability capability,
      int costPerRow,
      String nativeSource) {
    return new KernelDescriptor(
        implementation,
        definition,
        inputTypes,
        outputType,
        nullRule,
        errorBehavior,
        SideEffect.NONE,
        capability,
        costPerRow,
        1,
        FunctionOverload.CODEGEN_ABI_VERSION,
        "",
        nativeSource);
  }

  /** The definition method name of a comparison over one physical type. */
  private static KernelMethod comparisonDefinition(
      ScalarImplementation comparison, PhysicalTypeId type) {
    String op =
        switch (comparison) {
          case EQUALS -> "equals";
          case NOT_EQUALS -> "notEquals";
          case LESS_THAN -> "lessThan";
          case LESS_THAN_EQUALS -> "lessThanEquals";
          case GREATER_THAN -> "greaterThan";
          case GREATER_THAN_EQUALS -> "greaterThanEquals";
          case UNIMPLEMENTED, AND, IS_NOT_NULL, CONTAINS, TO_DATE, COUNT, SUM, AVG, MIN, MAX ->
              throw new IllegalArgumentException(comparison + " is not a comparison");
        };
    String suffix =
        switch (type) {
          case BOOL -> "Bool";
          case INT64 -> "Int64";
          case INT32 -> "Int32";
          case STRING -> "String";
          case INTERNAL_ID -> "InternalId";
          case ANY,
              INT16,
              INT8,
              UINT64,
              UINT32,
              UINT16,
              UINT8,
              INT128,
              DOUBLE,
              FLOAT,
              INTERVAL,
              ALP_EXCEPTION_FLOAT,
              ALP_EXCEPTION_DOUBLE,
              UINT128,
              JSON,
              LIST,
              ARRAY,
              STRUCT,
              POINTER ->
              throw new IllegalArgumentException("no comparison definition for " + type);
        };
    return new KernelMethod("ComparisonDefinitions", op + suffix);
  }
}
