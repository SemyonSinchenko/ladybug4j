package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.function.string.BlobUuidText;
import io.github.semyonsinchenko.ladybug4j.function.string.IntegerText;
import java.lang.foreign.MemorySegment;

/**
 * The per-value definitions of the casts between {@code STRING} and {@code BLOB}, {@code UUID} and
 * {@code JSON}, the casts of the 8- to 64-bit integers to {@code STRING}, and native's {@code
 * OCTET_LENGTH}, {@code ENCODE} and {@code DECODE}. A {@code UUID} operand is its stored {@code
 * INT128} as low and high words; an unsigned integer is held in the same-width primitive.
 */
public final class BlobUuidDefinitions {

  private BlobUuidDefinitions() {}

  public static boolean blobToText(
      MemorySegment data, long offset, int length, ValueWriter out, int position) {
    return BlobUuidText.blobToText(data, offset, length, out, position);
  }

  public static boolean textToBlob(
      MemorySegment data,
      long offset,
      int length,
      ValueWriter out,
      int position,
      ErrorSink errors) {
    return BlobUuidText.textToBlob(data, offset, length, out, position, errors);
  }

  public static FunctionValueException textToBlobFailure(
      MemorySegment data, long offset, int length, ValueWriter out, int position) {
    return FunctionValueException.conversion(BlobUuidText.blobFailureMessage(data, offset, length));
  }

  public static boolean uuidToText(long low, long high, ValueWriter out, int position) {
    return BlobUuidText.uuidToText(low, high, out, position);
  }

  public static boolean int8ToText(byte value, ValueWriter out, int position) {
    return IntegerText.signed(value, out, position);
  }

  public static boolean int16ToText(short value, ValueWriter out, int position) {
    return IntegerText.signed(value, out, position);
  }

  public static boolean int32ToText(int value, ValueWriter out, int position) {
    return IntegerText.signed(value, out, position);
  }

  public static boolean int64ToText(long value, ValueWriter out, int position) {
    return IntegerText.signed(value, out, position);
  }

  public static boolean uint8ToText(byte value, ValueWriter out, int position) {
    return IntegerText.signed(value & 0xFF, out, position);
  }

  public static boolean uint16ToText(short value, ValueWriter out, int position) {
    return IntegerText.signed(value & 0xFFFF, out, position);
  }

  public static boolean uint32ToText(int value, ValueWriter out, int position) {
    return IntegerText.signed(value & 0xFFFFFFFFL, out, position);
  }

  public static boolean uint64ToText(long value, ValueWriter out, int position) {
    return IntegerText.unsigned(value, out, position);
  }

  public static long textToUuidLow(MemorySegment data, long offset, int length) {
    return BlobUuidText.uuidWord(data, offset, length, false, null);
  }

  public static long textToUuidHigh(MemorySegment data, long offset, int length, ErrorSink errors) {
    return BlobUuidText.uuidWord(data, offset, length, true, errors);
  }

  public static FunctionValueException textToUuidHighFailure(
      MemorySegment data, long offset, int length) {
    return FunctionValueException.conversion(BlobUuidText.uuidFailureMessage(data, offset, length));
  }

  /**
   * The bytes unchanged: {@code STRING} to {@code JSON} and back, and native's {@code ENCODE}, a
   * {@code STRING}'s UTF-8 bytes as a {@code BLOB}.
   */
  public static boolean copyText(
      MemorySegment data, long offset, int length, ValueWriter out, int position) {
    return BlobUuidText.copyText(data, offset, length, out, position);
  }

  /** Native {@code OCTET_LENGTH}: the byte length of a {@code BLOB}. */
  public static long octetLength(MemorySegment data, long offset, int length) {
    return length;
  }

  /** Native {@code DECODE}: a {@code BLOB}'s bytes as a {@code STRING}, which must be UTF-8. */
  public static boolean decode(
      MemorySegment data,
      long offset,
      int length,
      ValueWriter out,
      int position,
      ErrorSink errors) {
    return BlobUuidText.decode(data, offset, length, out, position, errors);
  }

  public static FunctionValueException decodeFailure(
      MemorySegment data, long offset, int length, ValueWriter out, int position) {
    return FunctionValueException.runtime(
        "Failure in decode: could not convert blob to UTF8 string, the blob contained invalid"
            + " UTF8 characters");
  }
}
