package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.function.scalar.FloatingMath;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;

/**
 * The per-value checked integer arithmetic of native {@code Add}, {@code Subtract}, {@code
 * Multiply}, {@code Divide}, {@code Modulo} and {@code Negate}, and their failure methods. The
 * unsuffixed methods are the {@code INT64} (and {@code SERIAL}) overloads; every other width has
 * its own suffix and computes in its same-width Java primitive, signed narrow widths through a
 * wider intermediate and unsigned widths with unsigned conversions. Unsigned negation is checked: a
 * non-zero operand fails with the message of {@code 0 - operand}, where native's unchecked {@code
 * -input} wraps. Failure messages print unsigned operands as unsigned decimals. A {@code short} or
 * {@code byte} conditional casts its literal arm, because the generated-stage compiler types {@code
 * c ? 1 : x} as {@code int}.
 *
 * <p>The {@code Float} and {@code Double} overloads and {@code ^} are native's unchecked IEEE
 * arithmetic and have no failure methods.
 *
 * <p>A definition never traps: overflow is detected with sign tests or {@code Math.multiplyHigh},
 * and a zero divisor or {@code INT64} minimum over {@code -1} is replaced by a divisor of 1 after
 * the failure is recorded. Division truncates toward zero and the remainder takes the dividend's
 * sign, as in C++. The {@code ByMagic} overloads of the signed divisions and remainders take the
 * divisor's {@link DivisorMagic} reciprocal as two extra operands and agree with their plain
 * overload on every operand; a divisor without a reciprocal runs the plain overload. The failure
 * methods return native's message for the same operands, with its exception class: {@code
 * OverflowException} for a result out of range, {@code RuntimeException} for a zero divisor.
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

  public static long divideByMagic(long left, long right, long magic, int shift, ErrorSink errors) {
    long quotient =
        magic == 0
            ? ArithmeticDefinitions.divide(left, right, errors)
            : DivisorMagic.quotient(left, magic, shift);
    return (magic == 0 || right > 0 ? quotient : -quotient);
  }

  public static FunctionValueException divideByMagicFailure(
      long left, long right, long magic, int shift) {
    return ArithmeticDefinitions.divideFailure(left, right);
  }

  public static long moduloByMagic(long left, long right, long magic, int shift, ErrorSink errors) {
    long remainder =
        magic == 0
            ? ArithmeticDefinitions.modulo(left, right, errors)
            : left - DivisorMagic.quotient(left, magic, shift) * Math.abs((long) right);
    return remainder;
  }

  public static FunctionValueException moduloByMagicFailure(
      long left, long right, long magic, int shift) {
    return ArithmeticDefinitions.moduloFailure(left, right);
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

  public static int addInt32(int left, int right, ErrorSink errors) {
    long result = (long) left + right;
    if (result != (int) result) {
      errors.fail();
    }
    return (int) result;
  }

  public static FunctionValueException addInt32Failure(int left, int right) {
    return FunctionValueException.overflow(
        "Value " + left + " + " + right + " is not within INT32 range.");
  }

  public static int subtractInt32(int left, int right, ErrorSink errors) {
    long result = (long) left - right;
    if (result != (int) result) {
      errors.fail();
    }
    return (int) result;
  }

  public static FunctionValueException subtractInt32Failure(int left, int right) {
    return FunctionValueException.overflow(
        "Value " + left + " - " + right + " is not within INT32 range.");
  }

  public static int multiplyInt32(int left, int right, ErrorSink errors) {
    long result = (long) left * right;
    if (result != (int) result) {
      errors.fail();
    }
    return (int) result;
  }

  public static FunctionValueException multiplyInt32Failure(int left, int right) {
    return FunctionValueException.overflow(
        "Value " + left + " * " + right + " is not within INT32 range.");
  }

  public static int divideInt32(int left, int right, ErrorSink errors) {
    boolean undefined = right == 0 || (left == Integer.MIN_VALUE && right == -1);
    if (undefined) {
      errors.fail();
    }
    int divisor = undefined ? 1 : right;
    return (int) (left / divisor);
  }

  public static FunctionValueException divideInt32Failure(int left, int right) {
    return right == 0
        ? FunctionValueException.runtime("Divide by zero.")
        : FunctionValueException.overflow(
            "Value " + left + " / " + right + " is not within INT32 range.");
  }

  public static int moduloInt32(int left, int right, ErrorSink errors) {
    boolean undefined = right == 0 || (left == Integer.MIN_VALUE && right == -1);
    if (undefined) {
      errors.fail();
    }
    int divisor = undefined ? 1 : right;
    return (int) (left % divisor);
  }

  public static FunctionValueException moduloInt32Failure(int left, int right) {
    return right == 0
        ? FunctionValueException.runtime("Modulo by zero.")
        : FunctionValueException.overflow(
            "Value " + left + " % " + right + " is not within INT32 range.");
  }

  public static int divideInt32ByMagic(
      int left, int right, long magic, int shift, ErrorSink errors) {
    long quotient =
        magic == 0
            ? ArithmeticDefinitions.divideInt32(left, right, errors)
            : DivisorMagic.quotient(left, magic, shift);
    return (int) (magic == 0 || right > 0 ? quotient : -quotient);
  }

  public static FunctionValueException divideInt32ByMagicFailure(
      int left, int right, long magic, int shift) {
    return ArithmeticDefinitions.divideInt32Failure(left, right);
  }

  public static int moduloInt32ByMagic(
      int left, int right, long magic, int shift, ErrorSink errors) {
    long remainder =
        magic == 0
            ? ArithmeticDefinitions.moduloInt32(left, right, errors)
            : left - DivisorMagic.quotient(left, magic, shift) * Math.abs((long) right);
    return (int) remainder;
  }

  public static FunctionValueException moduloInt32ByMagicFailure(
      int left, int right, long magic, int shift) {
    return ArithmeticDefinitions.moduloInt32Failure(left, right);
  }

  public static int negateInt32(int operand, ErrorSink errors) {
    if (operand == Integer.MIN_VALUE) {
      errors.fail();
    }
    return (int) -operand;
  }

  public static FunctionValueException negateInt32Failure(int operand) {
    return FunctionValueException.overflow(
        "Value " + operand + " cannot be negated within INT32 range.");
  }

  public static short addInt16(short left, short right, ErrorSink errors) {
    int result = left + right;
    if (result != (short) result) {
      errors.fail();
    }
    return (short) result;
  }

  public static FunctionValueException addInt16Failure(short left, short right) {
    return FunctionValueException.overflow(
        "Value " + left + " + " + right + " is not within INT16 range.");
  }

  public static short subtractInt16(short left, short right, ErrorSink errors) {
    int result = left - right;
    if (result != (short) result) {
      errors.fail();
    }
    return (short) result;
  }

  public static FunctionValueException subtractInt16Failure(short left, short right) {
    return FunctionValueException.overflow(
        "Value " + left + " - " + right + " is not within INT16 range.");
  }

  public static short multiplyInt16(short left, short right, ErrorSink errors) {
    int result = left * right;
    if (result != (short) result) {
      errors.fail();
    }
    return (short) result;
  }

  public static FunctionValueException multiplyInt16Failure(short left, short right) {
    return FunctionValueException.overflow(
        "Value " + left + " * " + right + " is not within INT16 range.");
  }

  public static short divideInt16(short left, short right, ErrorSink errors) {
    boolean undefined = right == 0 || (left == Short.MIN_VALUE && right == -1);
    if (undefined) {
      errors.fail();
    }
    short divisor = undefined ? (short) 1 : right;
    return (short) (left / divisor);
  }

  public static FunctionValueException divideInt16Failure(short left, short right) {
    return right == 0
        ? FunctionValueException.runtime("Divide by zero.")
        : FunctionValueException.overflow(
            "Value " + left + " / " + right + " is not within INT16 range.");
  }

  public static short moduloInt16(short left, short right, ErrorSink errors) {
    boolean undefined = right == 0 || (left == Short.MIN_VALUE && right == -1);
    if (undefined) {
      errors.fail();
    }
    short divisor = undefined ? (short) 1 : right;
    return (short) (left % divisor);
  }

  public static FunctionValueException moduloInt16Failure(short left, short right) {
    return right == 0
        ? FunctionValueException.runtime("Modulo by zero.")
        : FunctionValueException.overflow(
            "Value " + left + " % " + right + " is not within INT16 range.");
  }

  public static short divideInt16ByMagic(
      short left, short right, long magic, int shift, ErrorSink errors) {
    long quotient =
        magic == 0
            ? ArithmeticDefinitions.divideInt16(left, right, errors)
            : DivisorMagic.quotient(left, magic, shift);
    return (short) (magic == 0 || right > 0 ? quotient : -quotient);
  }

  public static FunctionValueException divideInt16ByMagicFailure(
      short left, short right, long magic, int shift) {
    return ArithmeticDefinitions.divideInt16Failure(left, right);
  }

  public static short moduloInt16ByMagic(
      short left, short right, long magic, int shift, ErrorSink errors) {
    long remainder =
        magic == 0
            ? ArithmeticDefinitions.moduloInt16(left, right, errors)
            : left - DivisorMagic.quotient(left, magic, shift) * Math.abs((long) right);
    return (short) remainder;
  }

  public static FunctionValueException moduloInt16ByMagicFailure(
      short left, short right, long magic, int shift) {
    return ArithmeticDefinitions.moduloInt16Failure(left, right);
  }

  public static short negateInt16(short operand, ErrorSink errors) {
    if (operand == Short.MIN_VALUE) {
      errors.fail();
    }
    return (short) -operand;
  }

  public static FunctionValueException negateInt16Failure(short operand) {
    return FunctionValueException.overflow(
        "Value " + operand + " cannot be negated within INT16 range.");
  }

  public static byte addInt8(byte left, byte right, ErrorSink errors) {
    int result = left + right;
    if (result != (byte) result) {
      errors.fail();
    }
    return (byte) result;
  }

  public static FunctionValueException addInt8Failure(byte left, byte right) {
    return FunctionValueException.overflow(
        "Value " + left + " + " + right + " is not within INT8 range.");
  }

  public static byte subtractInt8(byte left, byte right, ErrorSink errors) {
    int result = left - right;
    if (result != (byte) result) {
      errors.fail();
    }
    return (byte) result;
  }

  public static FunctionValueException subtractInt8Failure(byte left, byte right) {
    return FunctionValueException.overflow(
        "Value " + left + " - " + right + " is not within INT8 range.");
  }

  public static byte multiplyInt8(byte left, byte right, ErrorSink errors) {
    int result = left * right;
    if (result != (byte) result) {
      errors.fail();
    }
    return (byte) result;
  }

  public static FunctionValueException multiplyInt8Failure(byte left, byte right) {
    return FunctionValueException.overflow(
        "Value " + left + " * " + right + " is not within INT8 range.");
  }

  public static byte divideInt8(byte left, byte right, ErrorSink errors) {
    boolean undefined = right == 0 || (left == Byte.MIN_VALUE && right == -1);
    if (undefined) {
      errors.fail();
    }
    byte divisor = undefined ? (byte) 1 : right;
    return (byte) (left / divisor);
  }

  public static FunctionValueException divideInt8Failure(byte left, byte right) {
    return right == 0
        ? FunctionValueException.runtime("Divide by zero.")
        : FunctionValueException.overflow(
            "Value " + left + " / " + right + " is not within INT8 range.");
  }

  public static byte moduloInt8(byte left, byte right, ErrorSink errors) {
    boolean undefined = right == 0 || (left == Byte.MIN_VALUE && right == -1);
    if (undefined) {
      errors.fail();
    }
    byte divisor = undefined ? (byte) 1 : right;
    return (byte) (left % divisor);
  }

  public static FunctionValueException moduloInt8Failure(byte left, byte right) {
    return right == 0
        ? FunctionValueException.runtime("Modulo by zero.")
        : FunctionValueException.overflow(
            "Value " + left + " % " + right + " is not within INT8 range.");
  }

  public static byte divideInt8ByMagic(
      byte left, byte right, long magic, int shift, ErrorSink errors) {
    long quotient =
        magic == 0
            ? ArithmeticDefinitions.divideInt8(left, right, errors)
            : DivisorMagic.quotient(left, magic, shift);
    return (byte) (magic == 0 || right > 0 ? quotient : -quotient);
  }

  public static FunctionValueException divideInt8ByMagicFailure(
      byte left, byte right, long magic, int shift) {
    return ArithmeticDefinitions.divideInt8Failure(left, right);
  }

  public static byte moduloInt8ByMagic(
      byte left, byte right, long magic, int shift, ErrorSink errors) {
    long remainder =
        magic == 0
            ? ArithmeticDefinitions.moduloInt8(left, right, errors)
            : left - DivisorMagic.quotient(left, magic, shift) * Math.abs((long) right);
    return (byte) remainder;
  }

  public static FunctionValueException moduloInt8ByMagicFailure(
      byte left, byte right, long magic, int shift) {
    return ArithmeticDefinitions.moduloInt8Failure(left, right);
  }

  public static byte negateInt8(byte operand, ErrorSink errors) {
    if (operand == Byte.MIN_VALUE) {
      errors.fail();
    }
    return (byte) -operand;
  }

  public static FunctionValueException negateInt8Failure(byte operand) {
    return FunctionValueException.overflow(
        "Value " + operand + " cannot be negated within INT8 range.");
  }

  public static long addUInt64(long left, long right, ErrorSink errors) {
    long sum = left + right;
    if (Long.compareUnsigned(sum, left) < 0) {
      errors.fail();
    }
    return sum;
  }

  public static long subtractUInt64(long left, long right, ErrorSink errors) {
    if (Long.compareUnsigned(left, right) < 0) {
      errors.fail();
    }
    return left - right;
  }

  public static long multiplyUInt64(long left, long right, ErrorSink errors) {
    if (Math.unsignedMultiplyHigh(left, right) != 0) {
      errors.fail();
    }
    return left * right;
  }

  public static FunctionValueException addUInt64Failure(long left, long right) {
    return FunctionValueException.overflow(
        "Value "
            + Long.toUnsignedString(left)
            + " + "
            + Long.toUnsignedString(right)
            + " is not within UINT64 range.");
  }

  public static FunctionValueException subtractUInt64Failure(long left, long right) {
    return FunctionValueException.overflow(
        "Value "
            + Long.toUnsignedString(left)
            + " - "
            + Long.toUnsignedString(right)
            + " is not within UINT64 range.");
  }

  /**
   * Native's {@code TryMultiply<uint64_t>} swaps its reference operands so the smaller comes first,
   * and the message prints them after the swap.
   */
  public static FunctionValueException multiplyUInt64Failure(long left, long right) {
    boolean swap = Long.compareUnsigned(left, right) > 0;
    return FunctionValueException.overflow(
        "Value "
            + Long.toUnsignedString(swap ? right : left)
            + " * "
            + Long.toUnsignedString(swap ? left : right)
            + " is not within UINT64 range.");
  }

  public static long divideUInt64(long left, long right, ErrorSink errors) {
    if (right == 0) {
      errors.fail();
    }
    long divisor = right == 0 ? 1 : right;
    return Long.divideUnsigned(left, divisor);
  }

  public static FunctionValueException divideUInt64Failure(long left, long right) {
    return FunctionValueException.runtime("Divide by zero.");
  }

  public static long moduloUInt64(long left, long right, ErrorSink errors) {
    if (right == 0) {
      errors.fail();
    }
    long divisor = right == 0 ? 1 : right;
    return Long.remainderUnsigned(left, divisor);
  }

  public static FunctionValueException moduloUInt64Failure(long left, long right) {
    return FunctionValueException.runtime("Modulo by zero.");
  }

  public static long negateUInt64(long operand, ErrorSink errors) {
    if (operand != 0) {
      errors.fail();
    }
    return -operand;
  }

  /** The message of {@code 0 - operand}, which negation equals. */
  public static FunctionValueException negateUInt64Failure(long operand) {
    return FunctionValueException.overflow(
        "Value 0 - " + Long.toUnsignedString(operand) + " is not within UINT64 range.");
  }

  public static int addUInt32(int left, int right, ErrorSink errors) {
    long result = Integer.toUnsignedLong(left) + Integer.toUnsignedLong(right);
    if (result > 0xFFFFFFFFL) {
      errors.fail();
    }
    return (int) result;
  }

  public static int subtractUInt32(int left, int right, ErrorSink errors) {
    long result = Integer.toUnsignedLong(left) - Integer.toUnsignedLong(right);
    if (result < 0) {
      errors.fail();
    }
    return (int) result;
  }

  public static int multiplyUInt32(int left, int right, ErrorSink errors) {
    long result = Integer.toUnsignedLong(left) * Integer.toUnsignedLong(right);
    if (Long.compareUnsigned(result, 0xFFFFFFFFL) > 0) {
      errors.fail();
    }
    return (int) result;
  }

  public static FunctionValueException addUInt32Failure(int left, int right) {
    return FunctionValueException.overflow(
        "Value "
            + Integer.toUnsignedString(left)
            + " + "
            + Integer.toUnsignedString(right)
            + " is not within UINT32 range.");
  }

  public static FunctionValueException subtractUInt32Failure(int left, int right) {
    return FunctionValueException.overflow(
        "Value "
            + Integer.toUnsignedString(left)
            + " - "
            + Integer.toUnsignedString(right)
            + " is not within UINT32 range.");
  }

  public static FunctionValueException multiplyUInt32Failure(int left, int right) {
    return FunctionValueException.overflow(
        "Value "
            + Integer.toUnsignedString(left)
            + " * "
            + Integer.toUnsignedString(right)
            + " is not within UINT32 range.");
  }

  public static int divideUInt32(int left, int right, ErrorSink errors) {
    if (right == 0) {
      errors.fail();
    }
    int divisor = right == 0 ? 1 : right;
    return Integer.divideUnsigned(left, divisor);
  }

  public static FunctionValueException divideUInt32Failure(int left, int right) {
    return FunctionValueException.runtime("Divide by zero.");
  }

  public static int moduloUInt32(int left, int right, ErrorSink errors) {
    if (right == 0) {
      errors.fail();
    }
    int divisor = right == 0 ? 1 : right;
    return Integer.remainderUnsigned(left, divisor);
  }

  public static FunctionValueException moduloUInt32Failure(int left, int right) {
    return FunctionValueException.runtime("Modulo by zero.");
  }

  public static int negateUInt32(int operand, ErrorSink errors) {
    if (operand != 0) {
      errors.fail();
    }
    return (int) -operand;
  }

  /** The message of {@code 0 - operand}, which negation equals. */
  public static FunctionValueException negateUInt32Failure(int operand) {
    return FunctionValueException.overflow(
        "Value 0 - " + Integer.toUnsignedString(operand) + " is not within UINT32 range.");
  }

  public static short addUInt16(short left, short right, ErrorSink errors) {
    int result = Short.toUnsignedInt(left) + Short.toUnsignedInt(right);
    if (result > 0xFFFF) {
      errors.fail();
    }
    return (short) result;
  }

  public static short subtractUInt16(short left, short right, ErrorSink errors) {
    int result = Short.toUnsignedInt(left) - Short.toUnsignedInt(right);
    if (result < 0) {
      errors.fail();
    }
    return (short) result;
  }

  public static short multiplyUInt16(short left, short right, ErrorSink errors) {
    // The exact product of two 16-bit unsigned values fits 32 unsigned bits.
    int result = Short.toUnsignedInt(left) * Short.toUnsignedInt(right);
    if (Integer.compareUnsigned(result, 0xFFFF) > 0) {
      errors.fail();
    }
    return (short) result;
  }

  public static FunctionValueException addUInt16Failure(short left, short right) {
    return FunctionValueException.overflow(
        "Value "
            + Short.toUnsignedInt(left)
            + " + "
            + Short.toUnsignedInt(right)
            + " is not within UINT16 range.");
  }

  public static FunctionValueException subtractUInt16Failure(short left, short right) {
    return FunctionValueException.overflow(
        "Value "
            + Short.toUnsignedInt(left)
            + " - "
            + Short.toUnsignedInt(right)
            + " is not within UINT16 range.");
  }

  public static FunctionValueException multiplyUInt16Failure(short left, short right) {
    return FunctionValueException.overflow(
        "Value "
            + Short.toUnsignedInt(left)
            + " * "
            + Short.toUnsignedInt(right)
            + " is not within UINT16 range.");
  }

  public static short divideUInt16(short left, short right, ErrorSink errors) {
    if (right == 0) {
      errors.fail();
    }
    short divisor = right == 0 ? (short) 1 : right;
    return (short) (Short.toUnsignedInt(left) / Short.toUnsignedInt(divisor));
  }

  public static FunctionValueException divideUInt16Failure(short left, short right) {
    return FunctionValueException.runtime("Divide by zero.");
  }

  public static short moduloUInt16(short left, short right, ErrorSink errors) {
    if (right == 0) {
      errors.fail();
    }
    short divisor = right == 0 ? (short) 1 : right;
    return (short) (Short.toUnsignedInt(left) % Short.toUnsignedInt(divisor));
  }

  public static FunctionValueException moduloUInt16Failure(short left, short right) {
    return FunctionValueException.runtime("Modulo by zero.");
  }

  public static short negateUInt16(short operand, ErrorSink errors) {
    if (operand != 0) {
      errors.fail();
    }
    return (short) -operand;
  }

  /** The message of {@code 0 - operand}, which negation equals. */
  public static FunctionValueException negateUInt16Failure(short operand) {
    return FunctionValueException.overflow(
        "Value 0 - " + Short.toUnsignedInt(operand) + " is not within UINT16 range.");
  }

  public static byte addUInt8(byte left, byte right, ErrorSink errors) {
    int result = Byte.toUnsignedInt(left) + Byte.toUnsignedInt(right);
    if (result > 0xFF) {
      errors.fail();
    }
    return (byte) result;
  }

  public static byte subtractUInt8(byte left, byte right, ErrorSink errors) {
    int result = Byte.toUnsignedInt(left) - Byte.toUnsignedInt(right);
    if (result < 0) {
      errors.fail();
    }
    return (byte) result;
  }

  public static byte multiplyUInt8(byte left, byte right, ErrorSink errors) {
    int result = Byte.toUnsignedInt(left) * Byte.toUnsignedInt(right);
    if (result > 0xFF) {
      errors.fail();
    }
    return (byte) result;
  }

  public static FunctionValueException addUInt8Failure(byte left, byte right) {
    return FunctionValueException.overflow(
        "Value "
            + Byte.toUnsignedInt(left)
            + " + "
            + Byte.toUnsignedInt(right)
            + " is not within UINT8 range.");
  }

  public static FunctionValueException subtractUInt8Failure(byte left, byte right) {
    return FunctionValueException.overflow(
        "Value "
            + Byte.toUnsignedInt(left)
            + " - "
            + Byte.toUnsignedInt(right)
            + " is not within UINT8 range.");
  }

  public static FunctionValueException multiplyUInt8Failure(byte left, byte right) {
    return FunctionValueException.overflow(
        "Value "
            + Byte.toUnsignedInt(left)
            + " * "
            + Byte.toUnsignedInt(right)
            + " is not within UINT8 range.");
  }

  public static byte divideUInt8(byte left, byte right, ErrorSink errors) {
    if (right == 0) {
      errors.fail();
    }
    byte divisor = right == 0 ? (byte) 1 : right;
    return (byte) (Byte.toUnsignedInt(left) / Byte.toUnsignedInt(divisor));
  }

  public static FunctionValueException divideUInt8Failure(byte left, byte right) {
    return FunctionValueException.runtime("Divide by zero.");
  }

  public static byte moduloUInt8(byte left, byte right, ErrorSink errors) {
    if (right == 0) {
      errors.fail();
    }
    byte divisor = right == 0 ? (byte) 1 : right;
    return (byte) (Byte.toUnsignedInt(left) % Byte.toUnsignedInt(divisor));
  }

  public static FunctionValueException moduloUInt8Failure(byte left, byte right) {
    return FunctionValueException.runtime("Modulo by zero.");
  }

  public static byte negateUInt8(byte operand, ErrorSink errors) {
    if (operand != 0) {
      errors.fail();
    }
    return (byte) -operand;
  }

  /** The message of {@code 0 - operand}, which negation equals. */
  public static FunctionValueException negateUInt8Failure(byte operand) {
    return FunctionValueException.overflow(
        "Value 0 - " + Byte.toUnsignedInt(operand) + " is not within UINT8 range.");
  }

  // Floating arithmetic: IEEE and unchecked, as native's; division by zero gives an
  // infinity or NaN. % is C fmod with its NaN results (FloatingMath). With two NaN operands x86-64
  // SSE returns the left one quieted, but Java leaves the operand order of a commutative operation
  // to the JIT, so a NaN left operand is returned explicitly: left + left is that NaN quieted.

  public static float addFloat(float left, float right) {
    return left != left ? left + left : left + right;
  }

  public static float subtractFloat(float left, float right) {
    return left != left ? left + left : left - right;
  }

  public static float multiplyFloat(float left, float right) {
    return left != left ? left + left : left * right;
  }

  public static float divideFloat(float left, float right) {
    return left != left ? left + left : left / right;
  }

  public static float moduloFloat(float left, float right) {
    return FloatingMath.modulo(left, right);
  }

  public static float negateFloat(float operand) {
    return -operand;
  }

  public static double addDouble(double left, double right) {
    return left != left ? left + left : left + right;
  }

  public static double subtractDouble(double left, double right) {
    return left != left ? left + left : left - right;
  }

  public static double multiplyDouble(double left, double right) {
    return left != left ? left + left : left * right;
  }

  public static double divideDouble(double left, double right) {
    return left != left ? left + left : left / right;
  }

  public static double moduloDouble(double left, double right) {
    return FloatingMath.modulo(left, right);
  }

  public static double negateDouble(double operand) {
    return -operand;
  }

  /** Native {@code ^} over {@code DOUBLE}: glibc {@code pow}, see {@link FloatingMath#power}. */
  public static double powerDouble(double left, double right) {
    return FloatingMath.power(left, right);
  }
}
