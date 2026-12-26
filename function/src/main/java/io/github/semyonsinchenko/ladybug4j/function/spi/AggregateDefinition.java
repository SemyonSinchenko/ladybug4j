package io.github.semyonsinchenko.ladybug4j.function.spi;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionImplementation;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.util.List;
import java.util.Objects;

/**
 * The definitions of a plugin's aggregate overload over one argument, with a fixed-width state of
 * {@code stateType} (a type {@link ScalarDefinition#carrier} supports), held in the aggregate
 * operator's off-heap state columns and spilled with them:
 *
 * <ul>
 *   <li>{@code initial}: {@code () -> S}, the state before the first value;
 *   <li>{@code update}: {@code (S, A) -> S}, called once per non-null value and unit of its
 *       multiplicity (a value a factorized input repeats three times is passed three times);
 *   <li>{@code combine}: {@code (S, S) -> S}, merging two partial states of one group;
 *   <li>{@code finish}: {@code (S) -> R}, the result of a group that saw a value.
 * </ul>
 *
 * <p>Null values are skipped; a group that saw no non-null value has a null result. A definition
 * should not allocate; one that throws fails the query with a function error naming the function.
 */
public record AggregateDefinition(
    LogicalTypeId stateType,
    MethodHandle initial,
    MethodHandle update,
    MethodHandle combine,
    MethodHandle finish)
    implements FunctionImplementation {

  public AggregateDefinition {
    Objects.requireNonNull(stateType, "stateType");
    Objects.requireNonNull(initial, "initial");
    Objects.requireNonNull(update, "update");
    Objects.requireNonNull(combine, "combine");
    Objects.requireNonNull(finish, "finish");
  }

  /**
   * Checks that this definition's handles have the types its state, {@code parameterTypes} (exactly
   * one) and {@code returnType} give.
   *
   * @throws IllegalArgumentException naming {@code function} otherwise
   */
  public void requireSignature(
      String function, List<LogicalTypeId> parameterTypes, LogicalTypeId returnType) {
    if (parameterTypes.size() != 1) {
      throw new IllegalArgumentException(
          function + ": a plugin aggregate takes exactly one argument");
    }
    Class<?> state = ScalarDefinition.carrier(function, stateType);
    Class<?> argument = ScalarDefinition.carrier(function, parameterTypes.getFirst());
    Class<?> result = ScalarDefinition.carrier(function, returnType);
    require(function, "initial", initial, MethodType.methodType(state));
    require(function, "update", update, MethodType.methodType(state, state, argument));
    require(function, "combine", combine, MethodType.methodType(state, state, state));
    require(function, "finish", finish, MethodType.methodType(result, state));
  }

  private static void require(
      String function, String role, MethodHandle handle, MethodType expected) {
    if (!handle.type().equals(expected)) {
      throw new IllegalArgumentException(
          function + ": " + role + " type " + handle.type() + " is not " + expected);
    }
  }
}
