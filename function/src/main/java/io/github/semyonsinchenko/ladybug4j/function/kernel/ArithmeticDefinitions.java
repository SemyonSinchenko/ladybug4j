package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;

/**
 * The per-value checked {@code INT64} arithmetic of native {@code Add}, {@code Subtract}, {@code
 * Multiply}, {@code Divide}, {@code Modulo} and {@code Negate}, and their failure methods.
 *
 * <p>A definition never traps: overflow is detected with sign tests or {@code Math.multiplyHigh},
 * and a zero divisor or {@code INT64} minimum over {@code -1} is replaced by a divisor of 1 after
 * the failure is recorded. Division truncates toward zero and the remainder takes the dividend's
 * sign, as in C++. The failure methods return native's message for the same operands, with its
 * exception class: {@code OverflowException} for a result out of range, {@code RuntimeException}
 * for a zero divisor.
 */
public final class ArithmeticDefinitions {

  private ArithmeticDefinitions() {}

  public static long add(long left, long right, ErrorSink errors) {
    long sum = left + right;
    if (((left ^ sum) & (right ^ sum)) < 0) {
      errors.fail();
    }
    return sum;
  }

  public static FunctionValueException addFailure(long left, long right) {
    return FunctionValueException.overflow(
        "Value " + left + " + " + right + " is not within INT64 range.");
  }

  public static long subtract(long left, long right, ErrorSink errors) {
    long difference = left - right;
    if (((left ^ right) & (left ^ difference)) < 0) {
      errors.fail();
    }
    return difference;
  }

  public static FunctionValueException subtractFailure(long left, long right) {
    return FunctionValueException.overflow(
        "Value " + left + " - " + right + " is not within INT64 range.");
  }

  public static long multiply(long left, long right, ErrorSink errors) {
    long product = left * right;
    if (Math.multiplyHigh(left, right) != (product >> 63)) {
      errors.fail();
    }
    return product;
  }

  public static FunctionValueException multiplyFailure(long left, long right) {
    return FunctionValueException.overflow(
        "Value " + left + " * " + right + " is not within INT64 range.");
  }

  public static long divide(long left, long right, ErrorSink errors) {
    boolean undefined = right == 0 || (left == Long.MIN_VALUE && right == -1);
    if (undefined) {
      errors.fail();
    }
    long divisor = undefined ? 1 : right;
    return left / divisor;
  }

  public static FunctionValueException divideFailure(long left, long right) {
    return right == 0
        ? FunctionValueException.runtime("Divide by zero.")
        : FunctionValueException.overflow(
            "Value " + left + " / " + right + " is not within INT64 range.");
  }

  public static long modulo(long left, long right, ErrorSink errors) {
    boolean undefined = right == 0 || (left == Long.MIN_VALUE && right == -1);
    if (undefined) {
      errors.fail();
    }
    long divisor = undefined ? 1 : right;
    return left % divisor;
  }

  public static FunctionValueException moduloFailure(long left, long right) {
    return right == 0
        ? FunctionValueException.runtime("Modulo by zero.")
        : FunctionValueException.overflow(
            "Value " + left + " % " + right + " is not within INT64 range.");
  }

  public static long negate(long operand, ErrorSink errors) {
    if (operand == Long.MIN_VALUE) {
      errors.fail();
    }
    return -operand;
  }

  public static FunctionValueException negateFailure(long operand) {
    return FunctionValueException.overflow(
        "Value " + operand + " cannot be negated within INT64 range.");
  }
}
