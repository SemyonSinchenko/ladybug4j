package io.github.semyonsinchenko.ladybug4j.processor.testing;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.kernel.MathDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RowReferenceEvaluator.Int;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.List;

/**
 * The row oracle's numeric functions and {@code XOR}. Integer functions are computed with {@link
 * BigInteger} and an explicit range check, and decimal ones with {@link BigDecimal}, independent of
 * the kernels; the {@code DOUBLE} and {@code FLOAT} functions call the per-value definitions, which
 * are thin {@link StrictMath} calls whose bit-exact results are the contract. Failure messages come
 * from the kernels' failure methods, because the message is not what this oracle checks.
 */
final class MathReference {

  private static final BigInteger FACTORIAL_LIMIT = BigInteger.valueOf(20);

  private MathReference() {}

  static boolean handles(ScalarImplementation implementation) {
    return switch (implementation.name()) {
      case "ABS",
          "FLOOR",
          "CEIL",
          "DECIMAL_FLOOR",
          "DECIMAL_CEIL",
          "GAMMA",
          "LGAMMA",
          "ROUND",
          "SIGN",
          "SQRT",
          "CBRT",
          "LN",
          "LOG10",
          "LOG2",
          "SIN",
          "COS",
          "TAN",
          "COT",
          "ASIN",
          "ACOS",
          "ATAN",
          "ATAN2",
          "DEGREES",
          "RADIANS",
          "EVEN",
          "FACTORIAL",
          "PI",
          "BITWISE_AND",
          "BITWISE_OR",
          "BITWISE_XOR",
          "BITSHIFT_LEFT",
          "BITSHIFT_RIGHT",
          "XOR" ->
          true;
      default -> false;
    };
  }

  /** The function over non-null arguments. */
  static Object evaluate(ScalarImplementation implementation, List<Object> arguments) {
    if (implementation == ScalarImplementation.PI) {
      return MathDefinitions.piDouble();
    }
    Object operand = arguments.getFirst();
    return switch (implementation.name()) {
      case "ABS", "FLOOR", "CEIL" -> sameType(implementation, operand);
      case "DECIMAL_FLOOR" -> ((BigDecimal) operand).setScale(0, RoundingMode.FLOOR);
      case "DECIMAL_CEIL" -> ((BigDecimal) operand).setScale(0, RoundingMode.CEILING);
      case "SIGN" ->
          switch (operand) {
            case Double d -> MathDefinitions.signDouble(d);
            case Float f -> MathDefinitions.signFloat(f);
            default -> (long) RowReferenceEvaluator.exact(operand).signum();
          };
      case "ROUND" -> MathDefinitions.roundDouble((Double) operand, (Long) arguments.get(1));
      case "ATAN2" -> MathDefinitions.atan2Double((Double) operand, (Double) arguments.get(1));
      case "FACTORIAL" -> factorial((Long) operand);
      case "BITWISE_AND" -> (Long) operand & (Long) arguments.get(1);
      case "BITWISE_OR" -> (Long) operand | (Long) arguments.get(1);
      case "BITWISE_XOR" -> (Long) operand ^ (Long) arguments.get(1);
      case "BITSHIFT_LEFT" -> (Long) operand << (int) ((Long) arguments.get(1) & 63);
      case "BITSHIFT_RIGHT" -> (Long) operand >> (int) ((Long) arguments.get(1) & 63);
      case "XOR" -> (Boolean) operand ^ (Boolean) arguments.get(1);
      default -> unaryDouble(implementation, (Double) operand);
    };
  }

  /** {@code ABS}, {@code FLOOR} and {@code CEIL}: the operand's type in, the same type out. */
  private static Object sameType(ScalarImplementation implementation, Object operand) {
    boolean abs = implementation == ScalarImplementation.ABS;
    boolean floor = implementation == ScalarImplementation.FLOOR;
    if (operand instanceof Double d) {
      return abs ? MathDefinitions.absDouble(d) : floor ? Math.floor(d) : Math.ceil(d);
    }
    if (operand instanceof Float f) {
      return abs ? Math.abs(f) : floor ? (float) Math.floor(f) : (float) Math.ceil(f);
    }
    if (operand instanceof BigDecimal decimal) {
      return abs ? decimal.abs() : decimal;
    }
    LogicalTypeId type = operand instanceof Int integer ? integer.type() : LogicalTypeId.INT64;
    BigInteger value = RowReferenceEvaluator.exact(operand);
    if (!abs) {
      return operand;
    }
    BigInteger result = value.abs();
    if (!RowReferenceEvaluator.inRange(type, result)) {
      throw absFailure(type, value.longValue());
    }
    return RowReferenceEvaluator.integer(type, result);
  }

  private static FunctionValueException absFailure(LogicalTypeId type, long value) {
    return switch (type.name()) {
      case "INT128" -> MathDefinitions.absInt128HighFailure(0, Long.MIN_VALUE);
      case "INT32" -> MathDefinitions.absInt32Failure((int) value);
      case "INT16" -> MathDefinitions.absInt16Failure((short) value);
      case "INT8" -> MathDefinitions.absInt8Failure((byte) value);
      default -> MathDefinitions.absInt64Failure(value);
    };
  }

  private static long factorial(long operand) {
    BigInteger product = BigInteger.ONE;
    for (long factor = 2; factor <= operand; factor++) {
      product = product.multiply(BigInteger.valueOf(factor));
      if (BigInteger.valueOf(factor).compareTo(FACTORIAL_LIMIT) > 0) {
        throw MathDefinitions.factorialInt64Failure(operand);
      }
    }
    return product.longValueExact();
  }

  private static double unaryDouble(ScalarImplementation implementation, double operand) {
    return switch (implementation.name()) {
      case "SQRT" -> MathDefinitions.sqrtDouble(operand);
      case "CBRT" -> MathDefinitions.cbrtDouble(operand);
      case "LN" -> MathDefinitions.lnDouble(operand);
      case "LOG10" -> MathDefinitions.log10Double(operand);
      case "LOG2" -> MathDefinitions.log2Double(operand);
      case "SIN" -> MathDefinitions.sinDouble(operand);
      case "COS" -> MathDefinitions.cosDouble(operand);
      case "TAN" -> MathDefinitions.tanDouble(operand);
      case "COT" -> MathDefinitions.cotDouble(operand);
      case "ASIN" -> MathDefinitions.asinDouble(operand);
      case "ACOS" -> MathDefinitions.acosDouble(operand);
      case "ATAN" -> MathDefinitions.atanDouble(operand);
      case "DEGREES" -> MathDefinitions.degreesDouble(operand);
      case "RADIANS" -> MathDefinitions.radiansDouble(operand);
      case "EVEN" -> MathDefinitions.evenDouble(operand);
      // The gamma port is checked against glibc's values by its own test, not by this oracle.
      case "GAMMA" -> MathDefinitions.gammaDouble(operand);
      case "LGAMMA" -> MathDefinitions.lgammaDouble(operand);
      default -> throw new AssertionError(implementation);
    };
  }
}
