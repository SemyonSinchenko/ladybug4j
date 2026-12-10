package io.github.semyonsinchenko.ladybug4j.function.string;

import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ValueWriter;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;

/**
 * Native {@code v0.22.1}'s text forms of {@code BLOB} and {@code UUID} (change 158): {@code
 * Blob::toString} and {@code Blob::fromString} ({@code src/common/types/blob.cpp}), {@code
 * UUID::toString} and {@code UUID::fromString} ({@code src/common/types/uuid.cpp}). A {@code UUID}
 * is its stored {@code INT128}, whose top bit native flips so that signed order is text order.
 *
 * <p>Lifetime: stateless.
 */
public final class BlobUuidText {

  private static final byte[] UPPER_HEX = "0123456789ABCDEF".getBytes(StandardCharsets.US_ASCII);
  private static final byte[] LOWER_HEX = "0123456789abcdef".getBytes(StandardCharsets.US_ASCII);

  /** {@link #parseBlob} results: success, or the first failure native reports. */
  public static final int OK = 0;

  public static final int NON_ASCII = 1;
  public static final int UNTERMINATED = 2;
  public static final int BAD_ESCAPE = 3;

  private BlobUuidText() {}

  private static int at(MemorySegment data, long position) {
    return data.get(ValueLayout.JAVA_BYTE, position) & 0xFF;
  }

  /** Native {@code isRegularChar}: printable ASCII except backslash and both quotes. */
  private static boolean regular(int value) {
    return value >= 32 && value <= 126 && value != '\\' && value != '\'' && value != '"';
  }

  /** Native {@code Blob::toString} of bytes {@code [start, start + length)}, appended. */
  public static void appendBlobText(MemorySegment data, long start, int length, ValueWriter out) {
    for (long i = start; i < start + length; i++) {
      int value = at(data, i);
      if (regular(value)) {
        out.appendByte((byte) value);
      } else {
        out.appendByte((byte) '\\');
        out.appendByte((byte) 'x');
        out.appendByte(UPPER_HEX[value >>> 4]);
        out.appendByte(UPPER_HEX[value & 0xF]);
      }
    }
  }

  /** {@link #appendBlobText} as a {@code String}, for result rendering boundaries. */
  public static String blobText(MemorySegment data, long start, int length) {
    StringBuilder out = new StringBuilder(length);
    for (long i = start; i < start + length; i++) {
      int value = at(data, i);
      if (regular(value)) {
        out.append((char) value);
      } else {
        out.append("\\x")
            .append((char) UPPER_HEX[value >>> 4])
            .append((char) UPPER_HEX[value & 0xF]);
      }
    }
    return out.toString();
  }

  private static void fail(ErrorSink errors) {
    if (errors != null) {
      errors.fail();
    }
  }

  private static int hex(int value) {
    if (value >= '0' && value <= '9') return value - '0';
    if (value >= 'a' && value <= 'f') return value - 'a' + 10;
    if (value >= 'A' && value <= 'F') return value - 'A' + 10;
    return -1;
  }

  /**
   * Native {@code Blob::getBlobSize} then {@code fromString}: each {@code \xHH} escape is one byte
   * and every other byte must be ASCII. Appends the bytes on success; returns the first failure in
   * text order otherwise, with nothing appended.
   */
  public static int parseBlob(MemorySegment data, long start, int length, ValueWriter out) {
    int failure = blobFailure(data, start, length);
    if (failure != OK) {
      return failure;
    }
    for (long i = start; i < start + length; i++) {
      int value = at(data, i);
      if (value == '\\') {
        out.appendByte((byte) ((hex(at(data, i + 2)) << 4) + hex(at(data, i + 3))));
        i += 3;
      } else {
        out.appendByte((byte) value);
      }
    }
    return OK;
  }

  /** The first failure of {@link #parseBlob} over the bytes, or {@link #OK}. */
  public static int blobFailure(MemorySegment data, long start, int length) {
    long end = start + length;
    for (long i = start; i < end; i++) {
      int value = at(data, i);
      if (value == '\\') {
        if (i + 4 > end) {
          return UNTERMINATED;
        }
        if (at(data, i + 1) != 'x' || hex(at(data, i + 2)) < 0 || hex(at(data, i + 3)) < 0) {
          return BAD_ESCAPE;
        }
        i += 3;
      } else if (value > 127) {
        return NON_ASCII;
      }
    }
    return OK;
  }

  /**
   * Native's {@code ConversionException} text, without its prefix, for a {@link #parseBlob}
   * failure.
   */
  public static String blobFailureMessage(MemorySegment data, long start, int length) {
    return switch (blobFailure(data, start, length)) {
      case NON_ASCII ->
          "Invalid byte encountered in STRING -> BLOB conversion. All"
              + " non-ascii characters must be escaped with hex codes (e.g. \\xAA)";
      case UNTERMINATED ->
          "Invalid hex escape code encountered in string -> blob"
              + " conversion: unterminated escape code at end of string";
      case BAD_ESCAPE -> {
        long end = start + length;
        long at = start;
        for (long i = start; i < end; i++) {
          if (at(data, i) == '\\') {
            if (at(data, i + 1) != 'x' || hex(at(data, i + 2)) < 0 || hex(at(data, i + 3)) < 0) {
              at = i;
              break;
            }
            i += 3;
          }
        }
        byte[] escape = data.asSlice(at, 4).toArray(ValueLayout.JAVA_BYTE);
        yield "Invalid hex escape code encountered in string -> blob"
            + " conversion: "
            + new String(escape, StandardCharsets.UTF_8);
      }
      default -> throw new IllegalStateException("no BLOB conversion failure");
    };
  }

  /** Native {@code UUID::toString} of the stored value: lower-case 8-4-4-4-12. */
  public static void appendUuidText(long low, long high, ValueWriter out) {
    long unflipped = high ^ Long.MIN_VALUE;
    for (int nibble = 0; nibble < 32; nibble++) {
      if (nibble == 8 || nibble == 12 || nibble == 16 || nibble == 20) {
        out.appendByte((byte) '-');
      }
      long word = nibble < 16 ? unflipped : low;
      int shift = (15 - (nibble & 15)) * 4;
      out.appendByte(LOWER_HEX[(int) ((word >>> shift) & 0xF)]);
    }
  }

  /** {@link #appendUuidText} as a {@code String}, for result rendering boundaries. */
  public static String uuidText(long low, long high) {
    StringBuilder out = new StringBuilder(36);
    long unflipped = high ^ Long.MIN_VALUE;
    for (int nibble = 0; nibble < 32; nibble++) {
      if (nibble == 8 || nibble == 12 || nibble == 16 || nibble == 20) {
        out.append('-');
      }
      long word = nibble < 16 ? unflipped : low;
      int shift = (15 - (nibble & 15)) * 4;
      out.append((char) LOWER_HEX[(int) ((word >>> shift) & 0xF)]);
    }
    return out.toString();
  }

  /**
   * Native {@code UUID::fromString}: optional matching braces, hyphens skipped anywhere, exactly 32
   * hex digits. Returns the stored high word (top bit flipped) when {@code high}, else the low
   * word; {@code errors}, when not null, records text that is not a UUID. Allocation-free, so a
   * kernel calls it once per word, the high word reporting the failure.
   */
  public static long uuidWord(
      MemorySegment data, long start, int length, boolean high, ErrorSink errors) {
    if (length == 0) {
      fail(errors);
      return 0;
    }
    int brackets = at(data, start) == '{' ? 1 : 0;
    if (brackets == 1 && at(data, start + length - 1) != '}') {
      fail(errors);
      return 0;
    }
    long low = 0;
    long top = 0;
    int count = 0;
    for (long i = start + brackets; i < start + length - brackets; i++) {
      int value = at(data, i);
      if (value == '-') {
        continue;
      }
      int digit = hex(value);
      if (count >= 32 || digit < 0) {
        fail(errors);
        return 0;
      }
      if (count >= 16) {
        low = (low << 4) | digit;
      } else {
        top = (top << 4) | digit;
      }
      count++;
    }
    if (count != 32) {
      fail(errors);
      return 0;
    }
    return high ? top ^ Long.MIN_VALUE : low;
  }

  /** Native's {@code ConversionException} text, without its prefix, for text that is not a UUID. */
  public static String uuidFailureMessage(MemorySegment data, long start, int length) {
    byte[] text = data.asSlice(start, length).toArray(ValueLayout.JAVA_BYTE);
    return "Invalid UUID: " + new String(text, StandardCharsets.UTF_8);
  }

  // Whole values for the kernel definitions of BlobUuidDefinitions.

  /** {@code CAST(BLOB AS STRING)} into {@code out} at {@code position}. */
  public static boolean blobToText(
      MemorySegment data, long start, int length, ValueWriter out, int position) {
    out.beginText();
    appendBlobText(data, start, length, out);
    out.endText(position);
    return true;
  }

  /** {@code CAST(STRING AS BLOB)}; a failure is recorded in {@code errors}. */
  public static boolean textToBlob(
      MemorySegment data, long start, int length, ValueWriter out, int position, ErrorSink errors) {
    out.beginText();
    if (parseBlob(data, start, length, out) != OK) {
      out.discardText();
      errors.fail();
      return false;
    }
    out.endText(position);
    return true;
  }

  /** {@code CAST(UUID AS STRING)}. */
  public static boolean uuidToText(long low, long high, ValueWriter out, int position) {
    out.beginText();
    appendUuidText(low, high, out);
    out.endText(position);
    return true;
  }

  /** The bytes unchanged. */
  public static boolean copyText(
      MemorySegment data, long start, int length, ValueWriter out, int position) {
    out.beginText();
    out.appendBytes(data, start, length);
    out.endText(position);
    return true;
  }

  /** Native {@code DECODE}: the bytes when valid UTF-8; a failure in {@code errors} otherwise. */
  public static boolean decode(
      MemorySegment data, long start, int length, ValueWriter out, int position, ErrorSink errors) {
    if (!TextFunctions.validUtf8(data, start, length)) {
      errors.fail();
      return false;
    }
    return copyText(data, start, length, out, position);
  }
}
