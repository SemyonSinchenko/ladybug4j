package io.github.semyonsinchenko.ladybug4j.function.model;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.FunctionMatcher;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * One function catalog entry: the upper-cased native name, its {@link FunctionKind}, and the
 * ordered overloads of its native function set. Overload order is the native registration order,
 * which native argument-mismatch messages list verbatim.
 *
 * <p>Native counterpart: {@code FunctionCatalogEntry} with its {@code function_set}. Lifetime:
 * immutable registry metadata ({@code IMMUTABLE_PLAN}).
 */
public record FunctionDescriptor(String name, FunctionKind kind, List<FunctionOverload> overloads) {

  public FunctionDescriptor {
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(kind, "kind");
    overloads = List.copyOf(overloads);
    if (!name.equals(name.toUpperCase(Locale.ROOT))) {
      throw new IllegalArgumentException("function names are upper-cased: " + name);
    }
    if (overloads.isEmpty()) {
      throw new IllegalArgumentException(name + " needs an overload");
    }
  }

  /**
   * Native {@code BuiltInFunctionsUtils::matchFunction}: the cheapest overload by summed cast cost,
   * ties broken by {@code getBestMatch}.
   *
   * @throws FunctionMismatchException with the native message when no overload accepts the types
   */
  public FunctionOverload matchScalar(List<LogicalTypeId> argumentTypes) {
    return FunctionMatcher.matchScalar(this, argumentTypes);
  }

  /**
   * Native {@code BuiltInFunctionsUtils::matchAggregateFunction}: exact parameter types and the
   * {@code DISTINCT} flag.
   *
   * @throws FunctionMismatchException with the native message when no overload accepts the types
   */
  public FunctionOverload matchAggregate(List<LogicalTypeId> argumentTypes, boolean distinct) {
    return FunctionMatcher.matchAggregate(this, argumentTypes, distinct);
  }
}
