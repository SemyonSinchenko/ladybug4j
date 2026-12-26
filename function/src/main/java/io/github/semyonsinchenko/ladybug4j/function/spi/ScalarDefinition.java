package io.github.semyonsinchenko.ladybug4j.function.spi;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionImplementation;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.util.List;
import java.util.Objects;

/**
 * The per-value definition of a plugin's scalar overload: a method handle over the Java carriers of
 * its parameter and return types, called once per non-null row. Supported types and carriers:
 * {@code INT64} {@code long}, {@code INT32} {@code int}, {@code DOUBLE} {@code double} and {@code
 * FLOAT} {@code float}; at most {@value #MAX_PARAMETERS} parameters.
 *
 * <p>A definition should not allocate or throw. One that throws fails the query with a function
 * error naming the function and the row; a null input gives a null result without a call.
 */
public record ScalarDefinition(MethodHandle handle) implements FunctionImplementation {

  /** The most parameters a plugin definition takes. */
  public static final int MAX_PARAMETERS = 3;

  public ScalarDefinition {
    Objects.requireNonNull(handle, "handle");
  }

  /**
   * Checks that this definition's handle takes the carriers of {@code parameterTypes} and returns
   * the carrier of {@code returnType}.
   *
   * @throws IllegalArgumentException naming {@code function} when a type has no carrier, there are
   *     too many parameters, or the handle's type differs
   */
  public void requireSignature(
      String function, List<LogicalTypeId> parameterTypes, LogicalTypeId returnType) {
    if (parameterTypes.size() > MAX_PARAMETERS) {
      throw new IllegalArgumentException(
          function + ": a plugin function takes at most " + MAX_PARAMETERS + " parameters");
    }
    Class<?>[] parameters = new Class<?>[parameterTypes.size()];
    for (int i = 0; i < parameters.length; i++) {
      parameters[i] = carrier(function, parameterTypes.get(i));
    }
    MethodType expected = MethodType.methodType(carrier(function, returnType), parameters);
    if (!handle.type().equals(expected)) {
      throw new IllegalArgumentException(
          function + ": definition type " + handle.type() + " is not " + expected);
    }
  }

  /**
   * The Java carrier of a supported plugin type.
   *
   * @throws IllegalArgumentException naming {@code function} for an unsupported type
   */
  public static Class<?> carrier(String function, LogicalTypeId type) {
    // An open subset of a closed enum: an if chain, so no switch needs a default arm.
    if (type == LogicalTypeId.INT64) {
      return long.class;
    }
    if (type == LogicalTypeId.INT32) {
      return int.class;
    }
    if (type == LogicalTypeId.DOUBLE) {
      return double.class;
    }
    if (type == LogicalTypeId.FLOAT) {
      return float.class;
    }
    throw new IllegalArgumentException(
        function + ": plugin functions do not support type " + type + " yet");
  }
}
