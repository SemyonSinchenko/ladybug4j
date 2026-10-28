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
 * CONTAINS}; string-to-date conversion; and the {@code COUNT} and {@code COUNT_STAR} aggregate
 * inputs.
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
   * descriptor of the same arity whose inputs are all {@link PhysicalTypeId#ANY}. For {@code
   * AGGREGATE} the result describes a count input; use {@link #forOverload} to resolve an aggregate
   * overload.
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
   *
   * <p>The {@code AGGREGATE} descriptors are the {@code COUNT} and {@code COUNT_STAR} inputs only,
   * so any other aggregate overload has no descriptor rather than borrowing a count's.
   */
  public static Optional<KernelDescriptor> forOverload(FunctionOverload overload) {
    if (overload.scalarImplementation() == ScalarImplementation.AGGREGATE
        && !overload.name().equals("COUNT")
        && !overload.name().equals("COUNT_STAR")) {
      return Optional.empty();
    }
    List<PhysicalTypeId> types = new ArrayList<>();
    for (LogicalTypeId parameter : overload.parameterTypes()) {
      boolean countedById =
          overload.scalarImplementation() == ScalarImplementation.AGGREGATE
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
            List.of(PhysicalTypeId.STRING),
            PhysicalTypeId.INT32,
            NullRule.PROPAGATE,
            ErrorBehavior.CONVERSION,
            VectorCapability.SCALAR_ONLY,
            16,
            "src/common/types/date_t.cpp"));
    for (PhysicalTypeId type : comparedTypes) {
      table.add(
          descriptor(
              ScalarImplementation.AGGREGATE,
              List.of(type),
              PhysicalTypeId.INT64,
              NullRule.IGNORE_NULLS,
              ErrorBehavior.NEVER,
              VectorCapability.SCALAR_ONLY,
              1,
              "src/function/aggregate/count.cpp"));
    }
    table.add(
        descriptor(
            ScalarImplementation.AGGREGATE,
            List.of(),
            PhysicalTypeId.INT64,
            NullRule.IGNORE_NULLS,
            ErrorBehavior.NEVER,
            VectorCapability.SCALAR_ONLY,
            1,
            "src/function/aggregate/count_star.cpp"));
    return List.copyOf(table);
  }

  private static KernelDescriptor descriptor(
      ScalarImplementation implementation,
      List<PhysicalTypeId> inputTypes,
      PhysicalTypeId outputType,
      NullRule nullRule,
      ErrorBehavior errorBehavior,
      VectorCapability capability,
      int costPerRow,
      String nativeSource) {
    return new KernelDescriptor(
        implementation,
        inputTypes,
        outputType,
        nullRule,
        errorBehavior,
        SideEffect.NONE,
        capability,
        costPerRow,
        1,
        FunctionOverload.CODEGEN_ABI_VERSION,
        nativeSource);
  }
}
