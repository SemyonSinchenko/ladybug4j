package io.github.semyonsinchenko.ladybug4j.common.compat.ser;

import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * A bounded little-endian cursor over one explicitly sized byte region of native-serialized data.
 * Primitive decoding mirrors {@code v0.21.1} {@code common::Serializer}/common::Deserializer} byte
 * layout: trivially copyable values are raw little-endian fields without implicit alignment, {@code
 * std::string} is a {@code uint64} byte length followed by UTF-8 bytes, vectors are a {@code
 * uint64} element count followed by elements, optional values are a one-byte {@code isNull} flag
 * followed by the value when that flag is false, and C++ enumerations serialize as their one-byte
 * underlying value. The debugging-info key/value pairs of {@code DESER_DEBUG} builds never occur:
 * the supported target is the normal non-{@code DESER_DEBUG} representation.
 *
 * <p>Every read validates the remaining region first. Truncation raises {@link FormatException}; a
 * declared length or count that exceeds the region or an explicit caller cap raises {@link
 * FormatException} before allocation; an unknown enumeration or polymorphic tag raises {@link
 * FormatException} instead of reinterpreting the value; required text must be well-formed UTF-8.
 * Unsigned 64-bit values are carried as two's-complement {@code long}; unsigned 32-bit page indices
 * are carried as raw {@code int} with {@code 0xFFFFFFFF} meaning native {@code INVALID_PAGE_IDX}.
 *
 * <p>Lifetime: borrows the caller's region for the cursor's lifetime ({@code BATCH_LOCAL}); the
 * region must outlive the cursor.
 */
public final class FormatReader {

  private static final int BOOL_FLAG_FALSE = 0;
  private static final int BOOL_FLAG_TRUE = 1;

  private final byte[] region;
  private final int origin;
  private final int limit;
  private int position;

  private FormatReader(byte[] region, int origin, int limit) {
    if (origin < 0 || limit < origin || limit > region.length) {
      throw new IllegalArgumentException(
          "invalid region bounds: origin="
              + origin
              + " limit="
              + limit
              + " bytes="
              + region.length);
    }
    this.region = region;
    this.origin = origin;
    this.limit = limit;
    this.position = origin;
  }

  /** A cursor over the whole array. */
  public static FormatReader over(byte[] region) {
    return new FormatReader(region, 0, region.length);
  }

  /** A cursor over {@code length} bytes starting at {@code offset}; bounds are checked once. */
  public static FormatReader over(byte[] region, int offset, int length) {
    if (offset < 0 || length < 0) {
      throw new IllegalArgumentException(
          "negative region offset or length: " + offset + ", " + length);
    }
    if (offset > region.length - length) {
      throw new IllegalArgumentException(
          "region ["
              + offset
              + ", "
              + (offset + length)
              + ") exceeds array of "
              + region.length
              + " bytes");
    }
    return new FormatReader(region, offset, offset + length);
  }

  /** Bytes consumed so far, relative to the region start. */
  public int position() {
    return position - origin;
  }

  /** Bytes remaining before the declared region boundary. */
  public int remaining() {
    return limit - position;
  }

  /** Whether at least one byte remains. */
  public boolean hasRemaining() {
    return position < limit;
  }

  /** A cursor over the next {@code length} bytes, which must exist; this cursor does not move. */
  public FormatReader slice(int length) {
    requireAvailable(length, "slice");
    return new FormatReader(region, position, position + length);
  }

  /** Consumes {@code count} bytes or fails when the region is truncated. */
  public void skip(int count) {
    requireAvailable(count, "skip");
    position += count;
  }

  /** Reads one unsigned byte (0-255). */
  public int readU8() {
    requireAvailable(1, "u8");
    return region[position++] & 0xFF;
  }

  /** Reads one signed byte. */
  public int readI8() {
    requireAvailable(1, "i8");
    return region[position++];
  }

  /**
   * Reads one native {@code bool}: one byte that must be exactly 0 or 1. Native serialization only
   * ever writes those two values; any other byte is treated as corruption and fails.
   */
  public boolean readBool() {
    int raw = readU8();
    if (raw == BOOL_FLAG_FALSE) {
      return false;
    }
    if (raw == BOOL_FLAG_TRUE) {
      return true;
    }
    throw new FormatException("invalid bool byte " + raw + " at offset " + (position - 1));
  }

  /** Reads one little-endian signed 16-bit integer. */
  public short readI16() {
    requireAvailable(2, "i16");
    short value = (short) ((region[position] & 0xFF) | ((region[position + 1] & 0xFF) << 8));
    position += 2;
    return value;
  }

  /** Reads one little-endian unsigned 16-bit integer (0-65535). */
  public int readU16() {
    return readI16() & 0xFFFF;
  }

  /** Reads one little-endian signed 32-bit integer. */
  public int readI32() {
    requireAvailable(4, "i32");
    int value =
        (region[position] & 0xFF)
            | ((region[position + 1] & 0xFF) << 8)
            | ((region[position + 2] & 0xFF) << 16)
            | ((region[position + 3] & 0xFF) << 24);
    position += 4;
    return value;
  }

  /** Reads one little-endian unsigned 32-bit integer as a non-negative long. */
  public long readU32() {
    return readI32() & 0xFFFFFFFFL;
  }

  /**
   * Reads one little-endian 64-bit integer; native unsigned 64-bit values keep two's-complement.
   */
  public long readI64() {
    requireAvailable(8, "i64");
    long value = 0;
    for (int i = 7; i >= 0; i--) {
      value = (value << 8) | (region[position + i] & 0xFFL);
    }
    position += 8;
    return value;
  }

  /** Reads one little-endian unsigned 64-bit integer as two's-complement {@code long}. */
  public long readU64() {
    return readI64();
  }

  /** Reads one IEEE-754 single-precision bit pattern as {@code float} without conversion. */
  public float readF32Bits() {
    return Float.intBitsToFloat(readI32());
  }

  /** Reads one IEEE-754 double-precision bit pattern as {@code double} without conversion. */
  public double readF64Bits() {
    return Double.longBitsToDouble(readI64());
  }

  /** Reads one native {@code int128_t}: little-endian low half, then little-endian high half. */
  public Int128 readInt128() {
    requireAvailable(Int128.NATIVE_BYTE_WIDTH, "int128");
    long low = 0;
    for (int i = 7; i >= 0; i--) {
      low = (low << 8) | (region[position + i] & 0xFFL);
    }
    long high = 0;
    for (int i = 15; i >= 8; i--) {
      high = (high << 8) | (region[position + i] & 0xFFL);
    }
    position += Int128.NATIVE_BYTE_WIDTH;
    return new Int128(low, high);
  }

  /** Reads one native {@code uuid} (a carried {@code int128_t}). */
  public NativeUuid readUuid() {
    return new NativeUuid(readInt128());
  }

  /**
   * Reads one native {@code std::string}: a {@code uint64} byte length followed by exactly that
   * many bytes, which must stay inside the region and inside {@code maxBytes} and must decode as
   * well-formed UTF-8. The cap bounds allocation before any byte is copied.
   */
  public String readString(int maxBytes) {
    if (maxBytes < 0) {
      throw new IllegalArgumentException("negative maximum string length " + maxBytes);
    }
    long length = readU64();
    if (length < 0 || length > maxBytes) {
      throw new FormatException(
          "string length "
              + Long.toUnsignedString(length)
              + " exceeds the configured maximum of "
              + maxBytes);
    }
    byte[] bytes = readBytes((int) length);
    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(java.nio.ByteBuffer.wrap(bytes))
          .toString();
    } catch (CharacterCodingException e) {
      throw new FormatException("string value is not well-formed UTF-8 (" + length + " bytes)", e);
    }
  }

  /**
   * Reads one native vector header: the {@code uint64} element count, checked against the caller's
   * cap and the bytes remaining for elements before any allocation or element decode. {@code
   * minimumElementBytes} is the smallest encoded width of one element, including its own mandatory
   * prefix for variable-width values.
   */
  public long readVectorCount(long maxElements, int minimumElementBytes) {
    if (maxElements < 0) {
      throw new IllegalArgumentException("negative maximum vector element count " + maxElements);
    }
    if (minimumElementBytes <= 0) {
      throw new IllegalArgumentException(
          "minimum vector element width must be positive: " + minimumElementBytes);
    }
    long count = readU64();
    if (count < 0 || count > maxElements) {
      throw new FormatException(
          "vector element count "
              + Long.toUnsignedString(count)
              + " exceeds the configured maximum of "
              + maxElements);
    }
    long minimumBytes;
    try {
      minimumBytes = Math.multiplyExact(count, (long) minimumElementBytes);
    } catch (ArithmeticException overflow) {
      throw new FormatException(
          "vector byte length overflows for "
              + count
              + " elements of at least "
              + minimumElementBytes
              + " bytes",
          overflow);
    }
    if (minimumBytes > remaining()) {
      throw new FormatException(
          "truncated input: vector declares "
              + count
              + " elements needing at least "
              + minimumBytes
              + " bytes but only "
              + remaining()
              + " remain");
    }
    return count;
  }

  /**
   * Reads the native optional-value flag and returns whether a value follows. Native writes {@code
   * true} for null/absent and {@code false} for present.
   */
  public boolean readOptionalPresent() {
    return !readBool();
  }

  /**
   * Reads one enumeration or polymorphic tag byte and validates membership. An unrecognized tag is
   * a hard failure: the value is never reinterpreted as another type.
   */
  public int readEnumU8(String what, int... allowedValues) {
    int raw = readU8();
    for (int allowed : allowedValues) {
      if (raw == allowed) {
        return raw;
      }
    }
    StringBuilder names = new StringBuilder();
    for (int i = 0; i < allowedValues.length; i++) {
      if (i > 0) {
        names.append(", ");
      }
      names.append(allowedValues[i]);
    }
    throw new FormatException("unknown " + what + " tag " + raw + "; expected one of: " + names);
  }

  /** Reads exactly {@code count} raw bytes; the region must hold them. */
  public byte[] readBytes(int count) {
    requireAvailable(count, "bytes");
    byte[] bytes = new byte[count];
    System.arraycopy(region, position, bytes, 0, count);
    position += count;
    return bytes;
  }

  /** The number of bytes available for {@code what}; fails with a bounded diagnostic otherwise. */
  private void requireAvailable(int count, String what) {
    if (count < 0) {
      throw new FormatException("negative read length for " + what);
    }
    if (count > limit - position) {
      throw new FormatException(
          "truncated input: "
              + what
              + " needs "
              + count
              + " bytes but only "
              + (limit - position)
              + " remain");
    }
  }
}
