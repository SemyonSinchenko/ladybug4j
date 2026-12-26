package io.github.semyonsinchenko.ladybug4j.testplugins;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.model.Determinism;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionDescriptor;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionKind;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.spi.AggregateDefinition;
import io.github.semyonsinchenko.ladybug4j.function.spi.FunctionLibrary;
import io.github.semyonsinchenko.ladybug4j.function.spi.ScalarDefinition;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.List;

/**
 * A test function library: {@code CUBE(INT64)}, {@code CUBE(DOUBLE)}, {@code HYPOT(DOUBLE,
 * DOUBLE)}, {@code HALF(INT32) -> FLOAT}, and {@code INVERSE(INT64) -> INT64}, which throws for
 * zero; and the aggregates {@code PRODUCT(INT64)} and {@code PRODUCT(INT32)} with an {@code INT64}
 * state that fail on overflow, and {@code SUMSQ(DOUBLE) -> DOUBLE}, each also {@code DISTINCT}.
 */
public final class MathFunctions implements FunctionLibrary {

  private final String name;

  public MathFunctions(String name) {
    this.name = name;
  }

  public static long cube(long value) {
    return value * value * value;
  }

  public static double cube(double value) {
    return value * value * value;
  }

  public static double hypot(double x, double y) {
    return Math.sqrt(x * x + y * y);
  }

  public static float half(int value) {
    return value / 2.0f;
  }

  public static long inverse(long value) {
    if (value == 0) {
      throw new ArithmeticException("no inverse of zero");
    }
    return 1_000_000 / value;
  }

  public static long one() {
    return 1;
  }

  public static long times(long state, long value) {
    return Math.multiplyExact(state, value);
  }

  public static long times(long state, int value) {
    return Math.multiplyExact(state, value);
  }

  public static long same(long state) {
    return state;
  }

  public static double zero() {
    return 0;
  }

  public static double addSquare(double state, double value) {
    return state + value * value;
  }

  public static double plus(double left, double right) {
    return left + right;
  }

  public static double same(double state) {
    return state;
  }

  @Override
  public String name() {
    return name;
  }

  @Override
  public String version() {
    return "1";
  }

  @Override
  public List<FunctionDescriptor> functions() {
    return List.of(
        function(
            "CUBE",
            overload("CUBE", "cube", LogicalTypeId.INT64, LogicalTypeId.INT64),
            overload("CUBE", "cube", LogicalTypeId.DOUBLE, LogicalTypeId.DOUBLE)),
        function(
            "HYPOT",
            overload(
                "HYPOT",
                "hypot",
                LogicalTypeId.DOUBLE,
                LogicalTypeId.DOUBLE,
                LogicalTypeId.DOUBLE)),
        function("HALF", overload("HALF", "half", LogicalTypeId.FLOAT, LogicalTypeId.INT32)),
        function(
            "INVERSE", overload("INVERSE", "inverse", LogicalTypeId.INT64, LogicalTypeId.INT64)),
        aggregate(
            "PRODUCT",
            LogicalTypeId.INT64,
            List.of(LogicalTypeId.INT64, LogicalTypeId.INT32),
            new String[] {"one", "times", "times", "same"}),
        aggregate(
            "SUMSQ",
            LogicalTypeId.DOUBLE,
            List.of(LogicalTypeId.DOUBLE),
            new String[] {"zero", "addSquare", "plus", "same"}));
  }

  /**
   * A plugin aggregate returning its {@code state} type over each argument type, plain and {@code
   * DISTINCT}, whose definitions are the static methods {@code methods} (initial, update, combine,
   * finish) of this class.
   */
  private static FunctionDescriptor aggregate(
      String name, LogicalTypeId state, List<LogicalTypeId> arguments, String[] methods) {
    Class<?> carrier = ScalarDefinition.carrier(name, state);
    List<FunctionOverload> overloads = new java.util.ArrayList<>();
    for (boolean distinct : new boolean[] {false, true}) {
      for (LogicalTypeId argument : arguments) {
        AggregateDefinition definition =
            new AggregateDefinition(
                state,
                find(methods[0], carrier),
                find(methods[1], carrier, carrier, ScalarDefinition.carrier(name, argument)),
                find(methods[2], carrier, carrier, carrier),
                find(methods[3], carrier, carrier));
        overloads.add(
            FunctionOverload.pluginAggregate(name, argument, state, distinct, definition));
      }
    }
    return new FunctionDescriptor(name, FunctionKind.AGGREGATE, overloads);
  }

  private static MethodHandle find(String method, Class<?> returnType, Class<?>... parameters) {
    try {
      return MethodHandles.lookup()
          .findStatic(MathFunctions.class, method, MethodType.methodType(returnType, parameters));
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  private static FunctionDescriptor function(String name, FunctionOverload... overloads) {
    return new FunctionDescriptor(name, FunctionKind.SCALAR, List.of(overloads));
  }

  /** A plugin overload over the static method {@code method} of this class. */
  public static FunctionOverload overload(
      String name, String method, LogicalTypeId returnType, LogicalTypeId... parameters) {
    Class<?>[] carriers = new Class<?>[parameters.length];
    for (int i = 0; i < parameters.length; i++) {
      carriers[i] = ScalarDefinition.carrier(name, parameters[i]);
    }
    try {
      return FunctionOverload.plugin(
          name,
          List.of(parameters),
          returnType,
          Determinism.DETERMINISTIC,
          new ScalarDefinition(
              MethodHandles.lookup()
                  .findStatic(
                      MathFunctions.class,
                      method,
                      MethodType.methodType(
                          ScalarDefinition.carrier(name, returnType), carriers))));
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }
}
