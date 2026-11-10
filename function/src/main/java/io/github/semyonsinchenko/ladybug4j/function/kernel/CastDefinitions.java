package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;

/**
 * The per-value casts between integer widths of native {@code CastToInt8} … {@code CastToUInt64}
 * ({@code cast_functions.h}). A widening cast is exact and has no failure method; a cast whose
 * source range exceeds the target range checks the value and fails with native's overflow message,
 * which has no trailing period. A {@code SERIAL} target uses the {@code INT64} cast and its message
 * names {@code INT64}, as native's does. Unsigned values are held in the same-width primitive.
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
}
