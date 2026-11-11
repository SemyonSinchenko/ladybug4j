package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.function.scalar.FloatingText;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;

/**
 * The per-value casts between integer widths of native {@code CastToInt8} … {@code CastToUInt64}
 * ({@code cast_functions.h}), and between integer and floating types. A widening cast is exact and
 * has no failure method; a cast whose source range exceeds the target range checks the value and
 * fails with native's overflow message, which has no trailing period. A {@code SERIAL} target uses
 * the {@code INT64} cast and its message names {@code INT64}, as native's does. Unsigned values are
 * held in the same-width primitive.
 *
 * <p>Shape rule: see {@link ComparisonDefinitions}.
 */
public final class CastDefinitions {

  private CastDefinitions() {}

  // Identity casts: TO_<T> over a T argument stays a function natively, and the cast between
  // SERIAL and INT64 shares the physical type.

  public static long castInt64ToInt64(long value) {
    return value;
  }

  public static int castInt32ToInt32(int value) {
    return value;
  }

  public static short castInt16ToInt16(short value) {
    return value;
  }

  public static byte castInt8ToInt8(byte value) {
    return value;
  }

  public static long castUInt64ToUInt64(long value) {
    return value;
  }

  public static int castUInt32ToUInt32(int value) {
    return value;
  }

  public static short castUInt16ToUInt16(short value) {
    return value;
  }

  public static byte castUInt8ToUInt8(byte value) {
    return value;
  }

  public static int castInt64ToInt32(long value, ErrorSink errors) {
    if (value < -2147483648L || value > 2147483647L) {
      errors.fail();
    }
    return (int) value;
  }

  public static FunctionValueException castInt64ToInt32Failure(long value) {
    return FunctionValueException.overflow("Value " + value + " is not within INT32 range");
  }

  public static short castInt64ToInt16(long value, ErrorSink errors) {
    if (value < -32768L || value > 32767L) {
      errors.fail();
    }
    return (short) value;
  }

  public static FunctionValueException castInt64ToInt16Failure(long value) {
    return FunctionValueException.overflow("Value " + value + " is not within INT16 range");
  }

  public static byte castInt64ToInt8(long value, ErrorSink errors) {
    if (value < -128L || value > 127L) {
      errors.fail();
    }
    return (byte) value;
  }

  public static FunctionValueException castInt64ToInt8Failure(long value) {
    return FunctionValueException.overflow("Value " + value + " is not within INT8 range");
  }

  public static long castInt64ToUInt64(long value, ErrorSink errors) {
    if (value < 0) {
      errors.fail();
    }
    return value;
  }

  public static FunctionValueException castInt64ToUInt64Failure(long value) {
    return FunctionValueException.overflow("Value " + value + " is not within UINT64 range");
  }

  public static int castInt64ToUInt32(long value, ErrorSink errors) {
    if (value < 0L || value > 4294967295L) {
      errors.fail();
    }
    return (int) value;
  }

  public static FunctionValueException castInt64ToUInt32Failure(long value) {
    return FunctionValueException.overflow("Value " + value + " is not within UINT32 range");
  }

  public static short castInt64ToUInt16(long value, ErrorSink errors) {
    if (value < 0L || value > 65535L) {
      errors.fail();
    }
    return (short) value;
  }

  public static FunctionValueException castInt64ToUInt16Failure(long value) {
    return FunctionValueException.overflow("Value " + value + " is not within UINT16 range");
  }

  public static byte castInt64ToUInt8(long value, ErrorSink errors) {
    if (value < 0L || value > 255L) {
      errors.fail();
    }
    return (byte) value;
  }

  public static FunctionValueException castInt64ToUInt8Failure(long value) {
    return FunctionValueException.overflow("Value " + value + " is not within UINT8 range");
  }

  public static long castInt32ToInt64(int value) {
    return value;
  }

  public static short castInt32ToInt16(int value, ErrorSink errors) {
    if (value < -32768L || value > 32767L) {
      errors.fail();
    }
    return (short) value;
  }

  public static FunctionValueException castInt32ToInt16Failure(int value) {
    return FunctionValueException.overflow("Value " + value + " is not within INT16 range");
  }

  public static byte castInt32ToInt8(int value, ErrorSink errors) {
    if (value < -128L || value > 127L) {
      errors.fail();
    }
    return (byte) value;
  }

  public static FunctionValueException castInt32ToInt8Failure(int value) {
    return FunctionValueException.overflow("Value " + value + " is not within INT8 range");
  }

  public static long castInt32ToUInt64(int value, ErrorSink errors) {
    if (value < 0) {
      errors.fail();
    }
    return value;
  }

  public static FunctionValueException castInt32ToUInt64Failure(int value) {
    return FunctionValueException.overflow("Value " + value + " is not within UINT64 range");
  }

  public static int castInt32ToUInt32(int value, ErrorSink errors) {
    if (value < 0L) {
      errors.fail();
    }
    return (int) value;
  }

  public static FunctionValueException castInt32ToUInt32Failure(int value) {
    return FunctionValueException.overflow("Value " + value + " is not within UINT32 range");
  }

  public static short castInt32ToUInt16(int value, ErrorSink errors) {
    if (value < 0L || value > 65535L) {
      errors.fail();
    }
    return (short) value;
  }

  public static FunctionValueException castInt32ToUInt16Failure(int value) {
    return FunctionValueException.overflow("Value " + value + " is not within UINT16 range");
  }

  public static byte castInt32ToUInt8(int value, ErrorSink errors) {
    if (value < 0L || value > 255L) {
      errors.fail();
    }
    return (byte) value;
  }

  public static FunctionValueException castInt32ToUInt8Failure(int value) {
    return FunctionValueException.overflow("Value " + value + " is not within UINT8 range");
  }

  public static long castInt16ToInt64(short value) {
    return value;
  }

  public static int castInt16ToInt32(short value) {
    return (int) value;
  }

  public static byte castInt16ToInt8(short value, ErrorSink errors) {
    if (value < -128L || value > 127L) {
      errors.fail();
    }
    return (byte) value;
  }

  public static FunctionValueException castInt16ToInt8Failure(short value) {
    return FunctionValueException.overflow("Value " + value + " is not within INT8 range");
  }

  public static long castInt16ToUInt64(short value, ErrorSink errors) {
    if (value < 0) {
      errors.fail();
    }
    return value;
  }

  public static FunctionValueException castInt16ToUInt64Failure(short value) {
    return FunctionValueException.overflow("Value " + value + " is not within UINT64 range");
  }

  public static int castInt16ToUInt32(short value, ErrorSink errors) {
    if (value < 0L) {
      errors.fail();
    }
    return (int) value;
  }

  public static FunctionValueException castInt16ToUInt32Failure(short value) {
    return FunctionValueException.overflow("Value " + value + " is not within UINT32 range");
  }

  public static short castInt16ToUInt16(short value, ErrorSink errors) {
    if (value < 0L) {
      errors.fail();
    }
    return (short) value;
  }

  public static FunctionValueException castInt16ToUInt16Failure(short value) {
    return FunctionValueException.overflow("Value " + value + " is not within UINT16 range");
  }

  public static byte castInt16ToUInt8(short value, ErrorSink errors) {
    if (value < 0L || value > 255L) {
      errors.fail();
    }
    return (byte) value;
  }

  public static FunctionValueException castInt16ToUInt8Failure(short value) {
    return FunctionValueException.overflow("Value " + value + " is not within UINT8 range");
  }

  public static long castInt8ToInt64(byte value) {
    return value;
  }

  public static int castInt8ToInt32(byte value) {
    return (int) value;
  }

  public static short castInt8ToInt16(byte value) {
    return (short) value;
  }

  public static long castInt8ToUInt64(byte value, ErrorSink errors) {
    if (value < 0) {
      errors.fail();
    }
    return value;
  }

  public static FunctionValueException castInt8ToUInt64Failure(byte value) {
    return FunctionValueException.overflow("Value " + value + " is not within UINT64 range");
  }

  public static int castInt8ToUInt32(byte value, ErrorSink errors) {
    if (value < 0L) {
      errors.fail();
    }
    return (int) value;
  }

  public static FunctionValueException castInt8ToUInt32Failure(byte value) {
    return FunctionValueException.overflow("Value " + value + " is not within UINT32 range");
  }

  public static short castInt8ToUInt16(byte value, ErrorSink errors) {
    if (value < 0L) {
      errors.fail();
    }
    return (short) value;
  }

  public static FunctionValueException castInt8ToUInt16Failure(byte value) {
    return FunctionValueException.overflow("Value " + value + " is not within UINT16 range");
  }

  public static byte castInt8ToUInt8(byte value, ErrorSink errors) {
    if (value < 0L) {
      errors.fail();
    }
    return (byte) value;
  }

  public static FunctionValueException castInt8ToUInt8Failure(byte value) {
    return FunctionValueException.overflow("Value " + value + " is not within UINT8 range");
  }

  public static long castUInt64ToInt64(long value, ErrorSink errors) {
    if (Long.compareUnsigned(value, Long.MAX_VALUE) > 0) {
      errors.fail();
    }
    return value;
  }

  public static FunctionValueException castUInt64ToInt64Failure(long value) {
    return FunctionValueException.overflow(
        "Value " + Long.toUnsignedString(value) + " is not within INT64 range");
  }

  public static int castUInt64ToInt32(long value, ErrorSink errors) {
    if (Long.compareUnsigned(value, 2147483647L) > 0) {
      errors.fail();
    }
    return (int) value;
  }

  public static FunctionValueException castUInt64ToInt32Failure(long value) {
    return FunctionValueException.overflow(
        "Value " + Long.toUnsignedString(value) + " is not within INT32 range");
  }

  public static short castUInt64ToInt16(long value, ErrorSink errors) {
    if (Long.compareUnsigned(value, 32767L) > 0) {
      errors.fail();
    }
    return (short) value;
  }

  public static FunctionValueException castUInt64ToInt16Failure(long value) {
    return FunctionValueException.overflow(
        "Value " + Long.toUnsignedString(value) + " is not within INT16 range");
  }

  public static byte castUInt64ToInt8(long value, ErrorSink errors) {
    if (Long.compareUnsigned(value, 127L) > 0) {
      errors.fail();
    }
    return (byte) value;
  }

  public static FunctionValueException castUInt64ToInt8Failure(long value) {
    return FunctionValueException.overflow(
        "Value " + Long.toUnsignedString(value) + " is not within INT8 range");
  }

  public static int castUInt64ToUInt32(long value, ErrorSink errors) {
    if (Long.compareUnsigned(value, 4294967295L) > 0) {
      errors.fail();
    }
    return (int) value;
  }

  public static FunctionValueException castUInt64ToUInt32Failure(long value) {
    return FunctionValueException.overflow(
        "Value " + Long.toUnsignedString(value) + " is not within UINT32 range");
  }

  public static short castUInt64ToUInt16(long value, ErrorSink errors) {
    if (Long.compareUnsigned(value, 65535L) > 0) {
      errors.fail();
    }
    return (short) value;
  }

  public static FunctionValueException castUInt64ToUInt16Failure(long value) {
    return FunctionValueException.overflow(
        "Value " + Long.toUnsignedString(value) + " is not within UINT16 range");
  }

  public static byte castUInt64ToUInt8(long value, ErrorSink errors) {
    if (Long.compareUnsigned(value, 255L) > 0) {
      errors.fail();
    }
    return (byte) value;
  }

  public static FunctionValueException castUInt64ToUInt8Failure(long value) {
    return FunctionValueException.overflow(
        "Value " + Long.toUnsignedString(value) + " is not within UINT8 range");
  }

  public static long castUInt32ToInt64(int value) {
    return Integer.toUnsignedLong(value);
  }

  public static int castUInt32ToInt32(int value, ErrorSink errors) {
    if (Integer.toUnsignedLong(value) > 2147483647L) {
      errors.fail();
    }
    return (int) Integer.toUnsignedLong(value);
  }

  public static FunctionValueException castUInt32ToInt32Failure(int value) {
    return FunctionValueException.overflow(
        "Value " + Integer.toUnsignedString(value) + " is not within INT32 range");
  }

  public static short castUInt32ToInt16(int value, ErrorSink errors) {
    if (Integer.toUnsignedLong(value) > 32767L) {
      errors.fail();
    }
    return (short) Integer.toUnsignedLong(value);
  }

  public static FunctionValueException castUInt32ToInt16Failure(int value) {
    return FunctionValueException.overflow(
        "Value " + Integer.toUnsignedString(value) + " is not within INT16 range");
  }

  public static byte castUInt32ToInt8(int value, ErrorSink errors) {
    if (Integer.toUnsignedLong(value) > 127L) {
      errors.fail();
    }
    return (byte) Integer.toUnsignedLong(value);
  }

  public static FunctionValueException castUInt32ToInt8Failure(int value) {
    return FunctionValueException.overflow(
        "Value " + Integer.toUnsignedString(value) + " is not within INT8 range");
  }

  public static long castUInt32ToUInt64(int value) {
    return Integer.toUnsignedLong(value);
  }

  public static short castUInt32ToUInt16(int value, ErrorSink errors) {
    if (Integer.toUnsignedLong(value) > 65535L) {
      errors.fail();
    }
    return (short) Integer.toUnsignedLong(value);
  }

  public static FunctionValueException castUInt32ToUInt16Failure(int value) {
    return FunctionValueException.overflow(
        "Value " + Integer.toUnsignedString(value) + " is not within UINT16 range");
  }

  public static byte castUInt32ToUInt8(int value, ErrorSink errors) {
    if (Integer.toUnsignedLong(value) > 255L) {
      errors.fail();
    }
    return (byte) Integer.toUnsignedLong(value);
  }

  public static FunctionValueException castUInt32ToUInt8Failure(int value) {
    return FunctionValueException.overflow(
        "Value " + Integer.toUnsignedString(value) + " is not within UINT8 range");
  }

  public static long castUInt16ToInt64(short value) {
    return Short.toUnsignedLong(value);
  }

  public static int castUInt16ToInt32(short value) {
    return (int) Short.toUnsignedLong(value);
  }

  public static short castUInt16ToInt16(short value, ErrorSink errors) {
    if (Short.toUnsignedLong(value) > 32767L) {
      errors.fail();
    }
    return (short) Short.toUnsignedLong(value);
  }

  public static FunctionValueException castUInt16ToInt16Failure(short value) {
    return FunctionValueException.overflow(
        "Value " + Short.toUnsignedInt(value) + " is not within INT16 range");
  }

  public static byte castUInt16ToInt8(short value, ErrorSink errors) {
    if (Short.toUnsignedLong(value) > 127L) {
      errors.fail();
    }
    return (byte) Short.toUnsignedLong(value);
  }

  public static FunctionValueException castUInt16ToInt8Failure(short value) {
    return FunctionValueException.overflow(
        "Value " + Short.toUnsignedInt(value) + " is not within INT8 range");
  }

  public static long castUInt16ToUInt64(short value) {
    return Short.toUnsignedLong(value);
  }

  public static int castUInt16ToUInt32(short value) {
    return (int) Short.toUnsignedLong(value);
  }

  public static byte castUInt16ToUInt8(short value, ErrorSink errors) {
    if (Short.toUnsignedLong(value) > 255L) {
      errors.fail();
    }
    return (byte) Short.toUnsignedLong(value);
  }

  public static FunctionValueException castUInt16ToUInt8Failure(short value) {
    return FunctionValueException.overflow(
        "Value " + Short.toUnsignedInt(value) + " is not within UINT8 range");
  }

  public static long castUInt8ToInt64(byte value) {
    return Byte.toUnsignedLong(value);
  }

  public static int castUInt8ToInt32(byte value) {
    return (int) Byte.toUnsignedLong(value);
  }

  public static short castUInt8ToInt16(byte value) {
    return (short) Byte.toUnsignedLong(value);
  }

  public static byte castUInt8ToInt8(byte value, ErrorSink errors) {
    if (Byte.toUnsignedLong(value) > 127L) {
      errors.fail();
    }
    return (byte) Byte.toUnsignedLong(value);
  }

  public static FunctionValueException castUInt8ToInt8Failure(byte value) {
    return FunctionValueException.overflow(
        "Value " + Byte.toUnsignedInt(value) + " is not within INT8 range");
  }

  public static long castUInt8ToUInt64(byte value) {
    return Byte.toUnsignedLong(value);
  }

  public static int castUInt8ToUInt32(byte value) {
    return (int) Byte.toUnsignedLong(value);
  }

  public static short castUInt8ToUInt16(byte value) {
    return (short) Byte.toUnsignedLong(value);
  }

  // Floating casts (change 122). Integer to floating rounds to nearest even; UINT64 halves with a
  // sticky bit first, because Java has no unsigned conversion. FLOAT to DOUBLE is exact and DOUBLE
  // to FLOAT unchecked, as native's. Floating to integer follows tryCastWithOverflowCheckFloat
  // (numeric_cast.h): the source must satisfy min <= v < max, the target's bounds as powers of
  // two (a FLOAT source widens to double exactly), then rounds half to even. A value just below
  // max passes native's check and rounds to max, which C++ converts with undefined behavior;
  // here it fails with native's overflow message (design P3). The failure methods render the
  // source value with native's %f.

  public static double castDoubleToDouble(double value) {
    return value;
  }

  public static float castFloatToFloat(float value) {
    return value;
  }

  public static double castFloatToDouble(float value) {
    return value;
  }

  public static float castDoubleToFloat(double value) {
    return (float) value;
  }

  public static double castInt64ToDouble(long value) {
    return (double) value;
  }

  public static float castInt64ToFloat(long value) {
    return (float) value;
  }

  public static double castInt32ToDouble(int value) {
    return value;
  }

  public static float castInt32ToFloat(int value) {
    return value;
  }

  public static double castInt16ToDouble(short value) {
    return value;
  }

  public static float castInt16ToFloat(short value) {
    return value;
  }

  public static double castInt8ToDouble(byte value) {
    return value;
  }

  public static float castInt8ToFloat(byte value) {
    return value;
  }

  public static double castUInt64ToDouble(long value) {
    return value >= 0 ? (double) value : (double) ((value >>> 1) | (value & 1)) * 2;
  }

  public static float castUInt64ToFloat(long value) {
    return value >= 0 ? (float) value : (float) ((value >>> 1) | (value & 1)) * 2;
  }

  public static double castUInt32ToDouble(int value) {
    return (double) (value & 0xFFFFFFFFL);
  }

  public static float castUInt32ToFloat(int value) {
    return (float) (value & 0xFFFFFFFFL);
  }

  public static double castUInt16ToDouble(short value) {
    return (double) (value & 0xFFFF);
  }

  public static float castUInt16ToFloat(short value) {
    return (float) (value & 0xFFFF);
  }

  public static double castUInt8ToDouble(byte value) {
    return (double) (value & 0xFF);
  }

  public static float castUInt8ToFloat(byte value) {
    return (float) (value & 0xFF);
  }

  public static long castDoubleToInt64(double value, ErrorSink errors) {
    double rounded = Math.rint(value);
    if (!(value >= -9.223372036854775808E18 && value < 9.223372036854775808E18)
        || rounded >= 9.223372036854775808E18) {
      errors.fail();
    }
    return (long) rounded;
  }

  public static FunctionValueException castDoubleToInt64Failure(double value) {
    return FunctionValueException.overflow(
        "Value " + FloatingText.fixed(value) + " is not within INT64 range");
  }

  public static int castDoubleToInt32(double value, ErrorSink errors) {
    double rounded = Math.rint(value);
    if (!(value >= -2147483648.0 && value < 2147483648.0) || rounded >= 2147483648.0) {
      errors.fail();
    }
    return (int) (long) rounded;
  }

  public static FunctionValueException castDoubleToInt32Failure(double value) {
    return FunctionValueException.overflow(
        "Value " + FloatingText.fixed(value) + " is not within INT32 range");
  }

  public static short castDoubleToInt16(double value, ErrorSink errors) {
    double rounded = Math.rint(value);
    if (!(value >= -32768.0 && value < 32768.0) || rounded >= 32768.0) {
      errors.fail();
    }
    return (short) (long) rounded;
  }

  public static FunctionValueException castDoubleToInt16Failure(double value) {
    return FunctionValueException.overflow(
        "Value " + FloatingText.fixed(value) + " is not within INT16 range");
  }

  public static byte castDoubleToInt8(double value, ErrorSink errors) {
    double rounded = Math.rint(value);
    if (!(value >= -128.0 && value < 128.0) || rounded >= 128.0) {
      errors.fail();
    }
    return (byte) (long) rounded;
  }

  public static FunctionValueException castDoubleToInt8Failure(double value) {
    return FunctionValueException.overflow(
        "Value " + FloatingText.fixed(value) + " is not within INT8 range");
  }

  public static long castDoubleToUInt64(double value, ErrorSink errors) {
    double rounded = Math.rint(value);
    if (!(value >= 0.0 && value < 1.8446744073709551616E19)
        || rounded >= 1.8446744073709551616E19) {
      errors.fail();
    }
    return rounded < 9.223372036854775808E18
        ? (long) rounded
        : (long) (rounded - 9.223372036854775808E18) ^ Long.MIN_VALUE;
  }

  public static FunctionValueException castDoubleToUInt64Failure(double value) {
    return FunctionValueException.overflow(
        "Value " + FloatingText.fixed(value) + " is not within UINT64 range");
  }

  public static int castDoubleToUInt32(double value, ErrorSink errors) {
    double rounded = Math.rint(value);
    if (!(value >= 0.0 && value < 4294967296.0) || rounded >= 4294967296.0) {
      errors.fail();
    }
    return (int) (long) rounded;
  }

  public static FunctionValueException castDoubleToUInt32Failure(double value) {
    return FunctionValueException.overflow(
        "Value " + FloatingText.fixed(value) + " is not within UINT32 range");
  }

  public static short castDoubleToUInt16(double value, ErrorSink errors) {
    double rounded = Math.rint(value);
    if (!(value >= 0.0 && value < 65536.0) || rounded >= 65536.0) {
      errors.fail();
    }
    return (short) (long) rounded;
  }

  public static FunctionValueException castDoubleToUInt16Failure(double value) {
    return FunctionValueException.overflow(
        "Value " + FloatingText.fixed(value) + " is not within UINT16 range");
  }

  public static byte castDoubleToUInt8(double value, ErrorSink errors) {
    double rounded = Math.rint(value);
    if (!(value >= 0.0 && value < 256.0) || rounded >= 256.0) {
      errors.fail();
    }
    return (byte) (long) rounded;
  }

  public static FunctionValueException castDoubleToUInt8Failure(double value) {
    return FunctionValueException.overflow(
        "Value " + FloatingText.fixed(value) + " is not within UINT8 range");
  }

  public static long castFloatToInt64(float value, ErrorSink errors) {
    double rounded = Math.rint(value);
    if (!(value >= -9.223372036854775808E18 && value < 9.223372036854775808E18)
        || rounded >= 9.223372036854775808E18) {
      errors.fail();
    }
    return (long) rounded;
  }

  public static FunctionValueException castFloatToInt64Failure(float value) {
    return FunctionValueException.overflow(
        "Value " + FloatingText.fixed(value) + " is not within INT64 range");
  }

  public static int castFloatToInt32(float value, ErrorSink errors) {
    double rounded = Math.rint(value);
    if (!(value >= -2147483648.0 && value < 2147483648.0) || rounded >= 2147483648.0) {
      errors.fail();
    }
    return (int) (long) rounded;
  }

  public static FunctionValueException castFloatToInt32Failure(float value) {
    return FunctionValueException.overflow(
        "Value " + FloatingText.fixed(value) + " is not within INT32 range");
  }

  public static short castFloatToInt16(float value, ErrorSink errors) {
    double rounded = Math.rint(value);
    if (!(value >= -32768.0 && value < 32768.0) || rounded >= 32768.0) {
      errors.fail();
    }
    return (short) (long) rounded;
  }

  public static FunctionValueException castFloatToInt16Failure(float value) {
    return FunctionValueException.overflow(
        "Value " + FloatingText.fixed(value) + " is not within INT16 range");
  }

  public static byte castFloatToInt8(float value, ErrorSink errors) {
    double rounded = Math.rint(value);
    if (!(value >= -128.0 && value < 128.0) || rounded >= 128.0) {
      errors.fail();
    }
    return (byte) (long) rounded;
  }

  public static FunctionValueException castFloatToInt8Failure(float value) {
    return FunctionValueException.overflow(
        "Value " + FloatingText.fixed(value) + " is not within INT8 range");
  }

  public static long castFloatToUInt64(float value, ErrorSink errors) {
    double rounded = Math.rint(value);
    if (!(value >= 0.0 && value < 1.8446744073709551616E19)
        || rounded >= 1.8446744073709551616E19) {
      errors.fail();
    }
    return rounded < 9.223372036854775808E18
        ? (long) rounded
        : (long) (rounded - 9.223372036854775808E18) ^ Long.MIN_VALUE;
  }

  public static FunctionValueException castFloatToUInt64Failure(float value) {
    return FunctionValueException.overflow(
        "Value " + FloatingText.fixed(value) + " is not within UINT64 range");
  }

  public static int castFloatToUInt32(float value, ErrorSink errors) {
    double rounded = Math.rint(value);
    if (!(value >= 0.0 && value < 4294967296.0) || rounded >= 4294967296.0) {
      errors.fail();
    }
    return (int) (long) rounded;
  }

  public static FunctionValueException castFloatToUInt32Failure(float value) {
    return FunctionValueException.overflow(
        "Value " + FloatingText.fixed(value) + " is not within UINT32 range");
  }

  public static short castFloatToUInt16(float value, ErrorSink errors) {
    double rounded = Math.rint(value);
    if (!(value >= 0.0 && value < 65536.0) || rounded >= 65536.0) {
      errors.fail();
    }
    return (short) (long) rounded;
  }

  public static FunctionValueException castFloatToUInt16Failure(float value) {
    return FunctionValueException.overflow(
        "Value " + FloatingText.fixed(value) + " is not within UINT16 range");
  }

  public static byte castFloatToUInt8(float value, ErrorSink errors) {
    double rounded = Math.rint(value);
    if (!(value >= 0.0 && value < 256.0) || rounded >= 256.0) {
      errors.fail();
    }
    return (byte) (long) rounded;
  }

  public static FunctionValueException castFloatToUInt8Failure(float value) {
    return FunctionValueException.overflow(
        "Value " + FloatingText.fixed(value) + " is not within UINT8 range");
  }
}
