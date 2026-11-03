package io.github.semyonsinchenko.ladybug4j.function;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * One native rewrite function set: the upper-cased native name and its ordered overloads as
 * parameter-type lists. Native {@code RewriteFunction} extends plain {@code Function}, so an
 * overload has no return type and no kernel; its {@code signatureToString()} prints only the
 * parameter list. Overload order is the native registration order, which native argument-mismatch
 * messages list verbatim.
 *
 * <p>Lifetime: immutable registry metadata ({@code IMMUTABLE_PLAN}).
 */
public record RewriteFunctionSet(String name, List<List<LogicalTypeId>> overloads) {

  public RewriteFunctionSet {
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(overloads, "overloads");
    List<List<LogicalTypeId>> copies = new ArrayList<>(overloads.size());
    for (List<LogicalTypeId> overload : overloads) {
      copies.add(List.copyOf(overload));
    }
    overloads = List.copyOf(copies);
    if (overloads.isEmpty()) {
      throw new IllegalArgumentException(name + " needs an overload");
    }
  }

  /**
   * Native {@code BuiltInFunctionsUtils::matchFunction} for this set: the cheapest overload by
   * summed cast cost, ties broken by {@code getBestMatch}. Returns the matched overload's parameter
   * types.
   *
   * @throws FunctionMismatchException with the native message when no overload accepts the types
   */
  public List<LogicalTypeId> match(List<LogicalTypeId> inputs) {
    return FunctionMatcher.matchRewrite(name, overloads, inputs);
  }
}
