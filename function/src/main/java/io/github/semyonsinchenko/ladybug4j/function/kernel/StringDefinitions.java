package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.function.string.StringKernels;
import io.github.semyonsinchenko.ladybug4j.function.string.TextFunctions;
import java.lang.foreign.MemorySegment;

/**
 * The per-value byte-string definitions: containment, and native's string functions of change 156
 * through {@link TextFunctions}. A computed string is appended to the batch's {@link ValueWriter};
 * a fallible one records its failure in the {@link ErrorSink}, and its failure method builds the
 * native error.
 */
public final class StringDefinitions {

  private StringDefinitions() {}

  private static final String TOO_LONG =
      "the result would exceed the maximum string size of " + TextFunctions.MAX_LENGTH + " bytes.";

  public static boolean contains(
      MemorySegment haystackData,
      long haystackOffset,
      int haystackLength,
      MemorySegment needleData,
      long needleOffset,
      int needleLength) {
    return StringKernels.contains(
        haystackData, haystackOffset, haystackLength, needleData, needleOffset, needleLength, null);
  }

  public static boolean startsWith(
      MemorySegment data,
      long offset,
      int length,
      MemorySegment prefixData,
      long prefixOffset,
      int prefixLength) {
    return TextFunctions.startsWith(data, offset, length, prefixData, prefixOffset, prefixLength);
  }

  public static boolean endsWith(
      MemorySegment data,
      long offset,
      int length,
      MemorySegment suffixData,
      long suffixOffset,
      int suffixLength) {
    return TextFunctions.endsWith(data, offset, length, suffixData, suffixOffset, suffixLength);
  }

  public static boolean lower(
      MemorySegment data,
      long offset,
      int length,
      ValueWriter out,
      int position,
      ErrorSink errors) {
    return TextFunctions.changeCase(data, offset, length, false, out, position, errors);
  }

  public static FunctionValueException lowerFailure(
      MemorySegment data, long offset, int length, ValueWriter out, int position) {
    return FunctionValueException.runtime("Failed calling LOWER: Invalid UTF-8.");
  }

  public static boolean upper(
      MemorySegment data,
      long offset,
      int length,
      ValueWriter out,
      int position,
      ErrorSink errors) {
    return TextFunctions.changeCase(data, offset, length, true, out, position, errors);
  }

  public static FunctionValueException upperFailure(
      MemorySegment data, long offset, int length, ValueWriter out, int position) {
    return FunctionValueException.runtime("Failed calling UPPER: Invalid UTF-8.");
  }

  public static boolean initCap(
      MemorySegment data,
      long offset,
      int length,
      ValueWriter out,
      int position,
      ErrorSink errors) {
    return TextFunctions.initCap(data, offset, length, out, position, errors);
  }

  /** Native {@code INITCAP} lower-cases first, so invalid UTF-8 fails as {@code LOWER}. */
  public static FunctionValueException initCapFailure(
      MemorySegment data, long offset, int length, ValueWriter out, int position) {
    return FunctionValueException.runtime("Failed calling LOWER: Invalid UTF-8.");
  }

  public static boolean trim(
      MemorySegment data, long offset, int length, ValueWriter out, int position) {
    return TextFunctions.trim(data, offset, length, true, true, out, position);
  }

  public static boolean ltrim(
      MemorySegment data, long offset, int length, ValueWriter out, int position) {
    return TextFunctions.trim(data, offset, length, true, false, out, position);
  }

  public static boolean rtrim(
      MemorySegment data, long offset, int length, ValueWriter out, int position) {
    return TextFunctions.trim(data, offset, length, false, true, out, position);
  }

  public static boolean repeat(
      MemorySegment data,
      long offset,
      int length,
      long count,
      ValueWriter out,
      int position,
      ErrorSink errors) {
    return TextFunctions.repeat(data, offset, length, count, out, position, errors);
  }

  public static FunctionValueException repeatFailure(
      MemorySegment data, long offset, int length, long count, ValueWriter out, int position) {
    return FunctionValueException.runtime("repeat(): " + TOO_LONG);
  }

  public static boolean replace(
      MemorySegment data,
      long offset,
      int length,
      MemorySegment searchData,
      long searchOffset,
      int searchLength,
      MemorySegment replacementData,
      long replacementOffset,
      int replacementLength,
      ValueWriter out,
      int position) {
    return TextFunctions.replace(
        data,
        offset,
        length,
        searchData,
        searchOffset,
        searchLength,
        replacementData,
        replacementOffset,
        replacementLength,
        out,
        position);
  }

  public static boolean lpad(
      MemorySegment data,
      long offset,
      int length,
      long width,
      MemorySegment padData,
      long padOffset,
      int padLength,
      ValueWriter out,
      int position,
      ErrorSink errors) {
    return TextFunctions.pad(
        data, offset, length, width, padData, padOffset, padLength, true, out, position, errors);
  }

  public static FunctionValueException lpadFailure(
      MemorySegment data,
      long offset,
      int length,
      long width,
      MemorySegment padData,
      long padOffset,
      int padLength,
      ValueWriter out,
      int position) {
    return FunctionValueException.runtime("lpad()/rpad(): " + TOO_LONG);
  }

  public static boolean rpad(
      MemorySegment data,
      long offset,
      int length,
      long width,
      MemorySegment padData,
      long padOffset,
      int padLength,
      ValueWriter out,
      int position,
      ErrorSink errors) {
    return TextFunctions.pad(
        data, offset, length, width, padData, padOffset, padLength, false, out, position, errors);
  }

  public static FunctionValueException rpadFailure(
      MemorySegment data,
      long offset,
      int length,
      long width,
      MemorySegment padData,
      long padOffset,
      int padLength,
      ValueWriter out,
      int position) {
    return FunctionValueException.runtime("lpad()/rpad(): " + TOO_LONG);
  }

  public static boolean substring(
      MemorySegment data,
      long offset,
      int length,
      long start,
      long count,
      ValueWriter out,
      int position) {
    return TextFunctions.substring(data, offset, length, start, count, out, position);
  }

  public static boolean left(
      MemorySegment data, long offset, int length, long count, ValueWriter out, int position) {
    return TextFunctions.leftOrRight(data, offset, length, count, true, out, position);
  }

  public static boolean right(
      MemorySegment data, long offset, int length, long count, ValueWriter out, int position) {
    return TextFunctions.leftOrRight(data, offset, length, count, false, out, position);
  }

  public static boolean reverse(
      MemorySegment data, long offset, int length, ValueWriter out, int position) {
    return TextFunctions.reverse(data, offset, length, out, position);
  }

  public static boolean extract(
      MemorySegment data, long offset, int length, long index, ValueWriter out, int position) {
    return TextFunctions.extract(data, offset, length, index, out, position);
  }

  public static boolean listExtract(
      MemorySegment data, long offset, int length, long index, ValueWriter out, int position) {
    return TextFunctions.listExtract(data, offset, length, index, out, position);
  }

  public static long size(MemorySegment data, long offset, int length) {
    return TextFunctions.size(data, offset, length);
  }

  public static boolean splitPart(
      MemorySegment data,
      long offset,
      int length,
      MemorySegment separatorData,
      long separatorOffset,
      int separatorLength,
      long index,
      ValueWriter out,
      int position) {
    return TextFunctions.splitPart(
        data,
        offset,
        length,
        separatorData,
        separatorOffset,
        separatorLength,
        index,
        out,
        position);
  }

  public static boolean stringSplit(
      MemorySegment data,
      long offset,
      int length,
      MemorySegment separatorData,
      long separatorOffset,
      int separatorLength,
      ListWriter out,
      int position) {
    return TextFunctions.stringSplit(
        data, offset, length, separatorData, separatorOffset, separatorLength, out, position);
  }

  public static boolean concat(ArgumentAccess arguments, ValueWriter out, int position) {
    return TextFunctions.concat(arguments, out, position);
  }

  public static boolean concatWs(ArgumentAccess arguments, ValueWriter out, int position) {
    return TextFunctions.concatWs(arguments, out, position);
  }

  public static long levenshtein(
      MemorySegment left,
      long leftOffset,
      int leftLength,
      MemorySegment right,
      long rightOffset,
      int rightLength,
      DistanceScratch scratch) {
    return TextFunctions.levenshtein(
        left, leftOffset, leftLength, right, rightOffset, rightLength, scratch);
  }
}
