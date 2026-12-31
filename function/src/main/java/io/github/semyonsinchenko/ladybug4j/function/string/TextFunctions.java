package io.github.semyonsinchenko.ladybug4j.function.string;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ArgumentAccess;
import io.github.semyonsinchenko.ladybug4j.function.kernel.DistanceScratch;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ListWriter;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ValueWriter;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * Native {@code v0.22.1} string functions over UTF-8 byte ranges: no {@code String} is created; a
 * computed result is appended to the batch's {@link ValueWriter}. Code points are decoded from the
 * bytes; case mapping is Unicode simple case mapping per code point, as native's {@code
 * utf8proc_tolower} and {@code utf8proc_toupper} are.
 *
 * <p>Lifetime: stateless.
 */
public final class TextFunctions {

  /** Native {@code string_t::MAX_LENGTH}: the largest string a function may produce. */
  public static final long MAX_LENGTH = 4_294_967_295L;

  private TextFunctions() {}

  private static byte at(MemorySegment data, long position) {
    return data.get(ValueLayout.JAVA_BYTE, position);
  }

  /** Native {@code STARTS_WITH} and {@code PREFIX}: a byte prefix. */
  public static boolean startsWith(
      MemorySegment data,
      long start,
      int length,
      MemorySegment prefix,
      long prefixStart,
      int prefixLength) {
    if (prefixLength > length) {
      return false;
    }
    return MemorySegment.mismatch(
            data, start, start + prefixLength, prefix, prefixStart, prefixStart + prefixLength)
        == -1;
  }

  /** Native {@code ENDS_WITH} and {@code SUFFIX}: a byte suffix. */
  public static boolean endsWith(
      MemorySegment data,
      long start,
      int length,
      MemorySegment suffix,
      long suffixStart,
      int suffixLength) {
    if (suffixLength > length) {
      return false;
    }
    long from = start + length - suffixLength;
    return MemorySegment.mismatch(
            data, from, from + suffixLength, suffix, suffixStart, suffixStart + suffixLength)
        == -1;
  }

  /**
   * The code point at {@code position}, or -1 for an invalid sequence; its byte length is the value
   * of {@link #sequenceLength} for the lead byte.
   */
  static int codePoint(MemorySegment data, long position, long end) {
    int lead = at(data, position) & 0xFF;
    int length = sequenceLength(lead);
    if (length <= 0 || position + length > end) {
      return -1;
    }
    int value =
        switch (length) {
          case 1 -> lead;
          case 2 -> lead & 0x1F;
          case 3 -> lead & 0x0F;
          default -> lead & 0x07;
        };
    for (int i = 1; i < length; i++) {
      int next = at(data, position + i) & 0xFF;
      if ((next & 0xC0) != 0x80) {
        return -1;
      }
      value = (value << 6) | (next & 0x3F);
    }
    // Overlong forms, surrogates and values past U+10FFFF are invalid, as in utf8proc.
    if ((length == 2 && value < 0x80)
        || (length == 3 && (value < 0x800 || (value >= 0xD800 && value <= 0xDFFF)))
        || (length == 4 && (value < 0x10000 || value > 0x10FFFF))) {
      return -1;
    }
    return value;
  }

  /** The byte length of the sequence a lead byte starts, or 0 for a byte that cannot lead. */
  static int sequenceLength(int lead) {
    if (lead < 0x80) return 1;
    if (lead < 0xC2) return 0;
    if (lead < 0xE0) return 2;
    if (lead < 0xF0) return 3;
    if (lead < 0xF5) return 4;
    return 0;
  }

  /**
   * Native {@code LOWER} or {@code UPPER}: every code point case-mapped, ASCII through the C
   * locale. Fails on invalid UTF-8.
   */
  public static boolean changeCase(
      MemorySegment data,
      long start,
      int length,
      boolean upper,
      ValueWriter out,
      int position,
      ErrorSink errors) {
    out.beginText();
    long end = start + length;
    for (long i = start; i < end; ) {
      // An ASCII run is copied once and mapped eight bytes at a time.
      int run = asciiRun(data, i, end);
      if (run > 0) {
        out.appendAsciiCase(data, i, run, upper);
        i += run;
        if (i == end) {
          break;
        }
      }
      int lead = at(data, i) & 0xFF;
      int codePoint = codePoint(data, i, end);
      if (codePoint < 0) {
        out.discardText();
        errors.fail();
        return false;
      }
      out.appendCodePoint(
          upper ? Utf8procTables.upper(codePoint) : Utf8procTables.lower(codePoint));
      i += sequenceLength(lead);
    }
    out.endText(position);
    return true;
  }

  private static int asciiCase(int value, boolean upper) {
    return AsciiCase.map(value, upper);
  }

  /**
   * Native {@code INITCAP}: the string lower-cased, then its first code point upper-cased. Native
   * writes the upper-case code point over the lower-case one in place, which corrupts the result
   * when their encodings differ in length; this writes the upper-case encoding whole.
   */
  public static boolean initCap(
      MemorySegment data, long start, int length, ValueWriter out, int position, ErrorSink errors) {
    out.beginText();
    long end = start + length;
    boolean first = true;
    for (long i = start; i < end; ) {
      int lead = at(data, i) & 0xFF;
      if (lead < 0x80) {
        out.appendByte((byte) asciiCase(lead, first));
        i++;
        first = false;
        continue;
      }
      int codePoint = codePoint(data, i, end);
      if (codePoint < 0) {
        out.discardText();
        errors.fail();
        return false;
      }
      int lower = Utf8procTables.lower(codePoint);
      out.appendCodePoint(first ? Utf8procTables.upper(lower) : lower);
      i += sequenceLength(lead);
      first = false;
    }
    out.endText(position);
    return true;
  }

  private static boolean space(byte value) {
    return value == ' ' || (value >= '\t' && value <= '\r');
  }

  /** Native {@code TRIM}, {@code LTRIM} and {@code RTRIM}: ASCII whitespace on either side. */
  public static boolean trim(
      MemorySegment data,
      long start,
      int length,
      boolean left,
      boolean right,
      ValueWriter out,
      int position) {
    long from = start;
    long to = start + length;
    if (left) {
      while (from < to && space(at(data, from))) from++;
    }
    if (right) {
      while (to > from && space(at(data, to - 1))) to--;
    }
    out.beginText();
    out.appendBytes(data, from, (int) (to - from));
    out.endText(position);
    return true;
  }

  /**
   * Native {@code REPEAT}: the string {@code count} times, empty for a count below one. Fails when
   * the result would pass native's maximum string size.
   */
  public static boolean repeat(
      MemorySegment data,
      long start,
      int length,
      long count,
      ValueWriter out,
      int position,
      ErrorSink errors) {
    out.beginText();
    if (count <= 0 || length == 0) {
      out.endText(position);
      return true;
    }
    if (count > MAX_LENGTH || length * count > MAX_LENGTH) {
      errors.fail();
      return false;
    }
    for (long i = 0; i < count; i++) {
      out.appendBytes(data, start, length);
    }
    out.endText(position);
    return true;
  }

  /** Native {@code REPLACE}: every occurrence of a non-empty search string replaced, left first. */
  public static boolean replace(
      MemorySegment data,
      long start,
      int length,
      MemorySegment search,
      long searchStart,
      int searchLength,
      MemorySegment replacement,
      long replacementStart,
      int replacementLength,
      ValueWriter out,
      int position) {
    out.beginText();
    if (searchLength == 0) {
      out.appendBytes(data, start, length);
      out.endText(position);
      return true;
    }
    long end = start + length;
    long copied = start;
    long i = start;
    while (i + searchLength <= end) {
      if (MemorySegment.mismatch(
              data, i, i + searchLength, search, searchStart, searchStart + searchLength)
          == -1) {
        out.appendBytes(data, copied, (int) (i - copied));
        out.appendBytes(replacement, replacementStart, replacementLength);
        i += searchLength;
        copied = i;
      } else {
        i++;
      }
    }
    out.appendBytes(data, copied, (int) (end - copied));
    out.endText(position);
    return true;
  }

  /**
   * Native {@code LPAD} ({@code left}) and {@code RPAD}: the string cut or padded to {@code width}
   * code points, the pad repeated by code point; a negative width is zero. An empty pad never pads,
   * so the result is the source cut to the width, whatever the width. Fails when a padded result
   * would pass native's maximum string size.
   */
  public static boolean pad(
      MemorySegment data,
      long start,
      int length,
      long width,
      MemorySegment padData,
      long padStart,
      int padLength,
      boolean left,
      ValueWriter out,
      int position,
      ErrorSink errors) {
    long count = Math.max(0, width);
    // An empty pad only cuts, so any width fits; otherwise the width bounds the product below.
    if (padLength > 0
        && (count > MAX_LENGTH
            || padSize(data, start, length, count, padData, padStart, padLength) > MAX_LENGTH)) {
      errors.fail();
      return false;
    }
    long sourceEnd = start;
    long sourceChars = 0;
    long end = start + length;
    while (sourceChars < count && sourceEnd < end) {
      sourceEnd += Math.max(1, sequenceLength(at(data, sourceEnd) & 0xFF));
      sourceChars++;
    }
    sourceEnd = Math.min(sourceEnd, end);
    long padChars = padLength == 0 ? 0 : count - sourceChars;
    out.beginText();
    if (!left) {
      out.appendBytes(data, start, (int) (sourceEnd - start));
    }
    appendPadding(padData, padStart, padLength, padChars, out);
    if (left) {
      out.appendBytes(data, start, (int) (sourceEnd - start));
    }
    out.endText(position);
    return true;
  }

  private static void appendPadding(
      MemorySegment padData, long padStart, int padLength, long chars, ValueWriter out) {
    long padEnd = padStart + padLength;
    long i = padStart;
    for (long c = 0; c < chars; c++) {
      if (i >= padEnd) {
        i = padStart;
      }
      int step = Math.max(1, sequenceLength(at(padData, i) & 0xFF));
      int bytes = (int) Math.min(step, padEnd - i);
      out.appendBytes(padData, i, bytes);
      i += bytes;
    }
  }

  /** The result size of a pad to {@code count} code points, as native's {@code paddedSize}. */
  private static long padSize(
      MemorySegment data,
      long start,
      int length,
      long count,
      MemorySegment padData,
      long padStart,
      int padLength) {
    long sourceBytes = 0;
    long sourceChars = 0;
    while (sourceChars < count && sourceBytes < length) {
      sourceBytes += Math.max(1, sequenceLength(at(data, start + sourceBytes) & 0xFF));
      sourceChars++;
    }
    sourceBytes = Math.min(sourceBytes, length);
    if (padLength == 0) {
      return sourceBytes;
    }
    long padCodePoints = 0;
    for (long i = 0; i < padLength; padCodePoints++) {
      i += Math.max(1, sequenceLength(at(padData, padStart + i) & 0xFF));
    }
    long padChars = count - sourceChars;
    long rest = padChars % padCodePoints;
    long restBytes = 0;
    for (long c = 0; c < rest; c++) {
      restBytes += Math.max(1, sequenceLength(at(padData, padStart + restBytes) & 0xFF));
    }
    return sourceBytes + (padChars / padCodePoints) * padLength + restBytes;
  }

  // Grapheme functions. Native segments with utf8proc_grapheme_callback, and takes
  // an ASCII fast path, by byte, when a scanned prefix holds no byte above 0x7F. A CR LF pair is
  // one grapheme but two bytes, so native's results depend on whether the string has a non-ASCII
  // byte (upstream #1444). Here the byte path runs only over ASCII without CR: every such byte is
  // a cluster of its own, so both paths count one unit, the grapheme cluster. An invalid UTF-8
  // byte segments as one code point of boundary class Other; native reads past such a sequence.

  /**
   * Whether bytes {@code [start, start + length)} are each a grapheme cluster of their own: ASCII
   * without CR, the only ASCII byte that joins its successor (CR LF).
   */
  private static boolean byteClusters(MemorySegment data, long start, long length) {
    return byteClusterRun(data, start, start + length) == length;
  }

  /**
   * The number of leading bytes of {@code [start, end)} that are ASCII and not CR, read eight bytes
   * at a time. The zero-byte test on {@code word ^ CR} can flag a byte only after a true CR, so the
   * lowest flagged byte is exact.
   */
  static int byteClusterRun(MemorySegment data, long start, long end) {
    long i = start;
    for (; i + Long.BYTES <= end; i += Long.BYTES) {
      long word = data.get(NativeLayouts.LE_LONG, i);
      long carriageReturns = word ^ 0x0D0D0D0D0D0D0D0DL;
      long stop =
          (word | ((carriageReturns - 0x0101010101010101L) & ~carriageReturns))
              & 0x8080808080808080L;
      if (stop != 0) {
        return (int) (i - start) + (Long.numberOfTrailingZeros(stop) >>> 3);
      }
    }
    while (i < end && at(data, i) >= 0 && at(data, i) != '\r') {
      i++;
    }
    return (int) (i - start);
  }

  /**
   * The number of leading ASCII bytes of {@code [start, end)}, read eight bytes at a time: the
   * first word with a high bit set locates the first non-ASCII byte.
   */
  static int asciiRun(MemorySegment data, long start, long end) {
    long i = start;
    for (; i + Long.BYTES <= end; i += Long.BYTES) {
      long high = data.get(NativeLayouts.LE_LONG, i) & 0x8080808080808080L;
      if (high != 0) {
        return (int) (i - start) + (Long.numberOfTrailingZeros(high) >>> 3);
      }
    }
    while (i < end && at(data, i) >= 0) {
      i++;
    }
    return (int) (i - start);
  }

  /** The byte length of the code point at {@code position}; an invalid byte is one. */
  private static int step(MemorySegment data, long position, long end) {
    int lead = at(data, position) & 0xFF;
    return codePoint(data, position, end) < 0 ? 1 : sequenceLength(lead);
  }

  /** The boundary class of the code point at {@code position}; an invalid byte is Other. */
  private static int boundClass(MemorySegment data, long position, long end) {
    int codePoint = codePoint(data, position, end);
    return codePoint < 0 ? Utf8procTables.OTHER : Utf8procTables.boundClass(codePoint);
  }

  /**
   * The end of the grapheme cluster that starts at {@code from}, a boundary. At a boundary
   * utf8proc's state is the class of the cluster's first code point, so the walk restarts there.
   */
  static long graphemeEnd(MemorySegment data, long from, long end) {
    int state = boundClass(data, from, end);
    long position = from + step(data, from, end);
    while (position < end) {
      long next = Utf8procTables.breakExtended(state, boundClass(data, position, end));
      if ((next >>> 32) != 0) {
        return position;
      }
      state = (int) next;
      position += step(data, position, end);
    }
    return end;
  }

  /** {@code SIZE} over a string: the grapheme cluster count. */
  public static long size(MemorySegment data, long start, int length) {
    if (byteClusters(data, start, length)) {
      return length;
    }
    long end = start + length;
    long count = 0;
    for (long position = start; position < end; position = graphemeEnd(data, position, end)) {
      count++;
    }
    return count;
  }

  /**
   * The byte offset of grapheme cluster {@code index} (0-based) from {@code start}, or -1 when the
   * string has fewer clusters; {@code end} itself for {@code index} equal to the count.
   */
  private static long graphemeOffset(MemorySegment data, long start, long end, long index) {
    long position = start;
    for (long i = 0; i < index; i++) {
      if (position >= end) {
        return -1;
      }
      position = graphemeEnd(data, position, end);
    }
    return position;
  }

  /**
   * Native {@code SUBSTRING(s, start, length)}: 1-based, by grapheme cluster. A start below one or
   * past the byte length, or a length below one, gives the empty string.
   */
  public static boolean substring(
      MemorySegment data,
      long start,
      int length,
      long from,
      long count,
      ValueWriter out,
      int position) {
    out.beginText();
    if (from < 1 || from > length || count < 1) {
      out.endText(position);
      return true;
    }
    long startIndex = from - 1;
    long endIndex = count >= length - startIndex ? length : startIndex + count;
    // One byte past the end is scanned for a combining mark, as native does.
    if (byteClusters(data, start, Math.min(length, endIndex + 1))) {
      long copied = Math.min(count, length - from + 1);
      out.appendBytes(data, start + from - 1, (int) copied);
      out.endText(position);
      return true;
    }
    long end = start + length;
    long first = graphemeOffset(data, start, end, startIndex);
    if (first < 0 || first >= end) {
      out.endText(position);
      return true;
    }
    long last = first;
    for (long i = startIndex; i < endIndex && last < end; i++) {
      last = graphemeEnd(data, last, end);
    }
    out.appendBytes(data, first, (int) (last - first));
    out.endText(position);
    return true;
  }

  /** Native {@code LEFT} and {@code RIGHT}: the first or last {@code count} clusters. */
  public static boolean leftOrRight(
      MemorySegment data,
      long start,
      int length,
      long count,
      boolean left,
      ValueWriter out,
      int position) {
    long size = size(data, start, length);
    long taken = count > -1 ? Math.min(size, count) : Math.max(size + count, 0);
    return substring(data, start, length, left ? 1 : size - taken + 1, taken, out, position);
  }

  /** {@code REVERSE}: the grapheme clusters reversed. */
  public static boolean reverse(
      MemorySegment data, long start, int length, ValueWriter out, int position) {
    out.beginText();
    long end = start + length;
    if (byteClusters(data, start, length)) {
      for (long i = end - 1; i >= start; i--) {
        out.appendByte(at(data, i));
      }
      out.endText(position);
      return true;
    }
    // Each cluster goes to its mirrored offset, as native writes it.
    out.extendText(length);
    for (long from = start; from < end; ) {
      long to = graphemeEnd(data, from, end);
      out.putText((int) (end - to), data, from, (int) (to - from));
      from = to;
    }
    out.endText(position);
    return true;
  }

  /**
   * {@code ARRAY_EXTRACT} over a string: the cluster at the 1-based {@code index}, counting from
   * the end for a negative one, and empty for index 0 or an index past either end. Native clamps an
   * index past an end to the last or first cluster (upstream #1441).
   */
  public static boolean extract(
      MemorySegment data, long start, int length, long index, ValueWriter out, int position) {
    out.beginText();
    long size = size(data, start, length);
    if (index == 0 || index > size || index < -size) {
      out.endText(position);
      return true;
    }
    long at = index > 0 ? index : size + index + 1;
    if (byteClusters(data, start, Math.min(at + 1, length))) {
      out.appendBytes(data, start + at - 1, (int) Math.min(1, length - at + 1));
      out.endText(position);
      return true;
    }
    long end = start + length;
    long first = graphemeOffset(data, start, end, at - 1);
    out.appendBytes(data, first, (int) (graphemeEnd(data, first, end) - first));
    out.endText(position);
    return true;
  }

  /**
   * {@code LIST_EXTRACT} over a string, {@link #extract}; a string never has more clusters than
   * bytes, so an index past the byte length is empty without counting.
   */
  public static boolean listExtract(
      MemorySegment data, long start, int length, long index, ValueWriter out, int position) {
    if (length < index) {
      out.beginText();
      out.endText(position);
      return true;
    }
    return extract(data, start, length, index, out, position);
  }

  /**
   * The next separator position at or after {@code from}, or -1; native {@code findDelim}. An empty
   * separator splits after every byte but the last.
   */
  private static long findSeparator(
      MemorySegment data,
      long from,
      long end,
      MemorySegment separator,
      long separatorStart,
      int separatorLength) {
    if (separatorLength == 0) {
      return from < end - 1 ? from + 1 : -1;
    }
    for (long i = from; i + separatorLength <= end; i++) {
      if (MemorySegment.mismatch(
              data,
              i,
              i + separatorLength,
              separator,
              separatorStart,
              separatorStart + separatorLength)
          == -1) {
        return i;
      }
    }
    return -1;
  }

  /**
   * Native {@code SPLIT_PART}: part {@code index} (1-based) of native's {@code StringUtils::split},
   * which drops empty parts except the last; empty for an index out of range. An empty separator
   * splits by byte, as native does.
   */
  public static boolean splitPart(
      MemorySegment data,
      long start,
      int length,
      MemorySegment separator,
      long separatorStart,
      int separatorLength,
      long index,
      ValueWriter out,
      int position) {
    out.beginText();
    long end = start + length;
    long from = start;
    long kept = 0;
    while (index > kept) {
      long found = findSeparator(data, from, end, separator, separatorStart, separatorLength);
      long partEnd = found < 0 ? end : found;
      if (found < 0 || partEnd > from) {
        kept++;
        if (kept == index) {
          out.appendBytes(data, from, (int) (partEnd - from));
          break;
        }
      }
      if (found < 0) {
        break;
      }
      from = found + separatorLength;
    }
    out.endText(position);
    return true;
  }

  /**
   * Native {@code STRING_SPLIT}: the parts of {@code StringUtils::split(input, separator)}, the
   * split {@link #splitPart} reads, as a list. Empty parts are dropped except the last, so the
   * empty string gives one empty part; an empty separator splits after every byte but the last.
   */
  public static boolean stringSplit(
      MemorySegment data,
      long start,
      int length,
      MemorySegment separator,
      long separatorStart,
      int separatorLength,
      ListWriter out,
      int position) {
    out.begin(position);
    long end = start + length;
    long from = start;
    while (true) {
      long found = findSeparator(data, from, end, separator, separatorStart, separatorLength);
      if (found < 0) {
        break;
      }
      if (found > from) {
        out.appendText(data, from, (int) (found - from));
      }
      from = found + separatorLength;
    }
    out.appendText(data, from, (int) (end - from));
    out.end(position);
    return true;
  }

  /**
   * Native {@code CONCAT}: the valid arguments in order; null arguments are skipped, so the result
   * is never null.
   */
  public static boolean concat(ArgumentAccess arguments, ValueWriter out, int position) {
    out.beginText();
    appendValid(arguments, 0, position, null, out);
    out.endText(position);
    return true;
  }

  /**
   * Native {@code CONCAT_WS}: null for a null separator, else the valid arguments after it joined
   * by the separator, nulls skipped.
   */
  public static boolean concatWs(ArgumentAccess arguments, ValueWriter out, int position) {
    VectorView separator = arguments.access(0).view();
    int separatorRow = arguments.row(0, position);
    if (!separator.isValid(separatorRow)) {
      out.setNull(position);
      return true;
    }
    out.beginText();
    appendValid(arguments, 1, position, separator, out);
    out.endText(position);
    return true;
  }

  /**
   * Appends the valid string arguments from {@code first} on, with the separator's value at row
   * {@code position} between two of them when {@code separator} is given.
   */
  private static void appendValid(
      ArgumentAccess arguments, int first, int position, VectorView separator, ValueWriter out) {
    long separatorStart = 0;
    int separatorLength = 0;
    if (separator != null) {
      int row = arguments.row(0, position);
      separatorStart = separator.utf8Start(row);
      separatorLength = (int) (separator.utf8End(row) - separatorStart);
    }
    boolean emitted = false;
    for (int i = first; i < arguments.count(); i++) {
      VectorView argument = arguments.access(i).view();
      int row = arguments.row(i, position);
      if (!argument.isValid(row)) {
        continue;
      }
      if (emitted && separator != null) {
        out.appendBytes(separator.data(), separatorStart, separatorLength);
      }
      long start = argument.utf8Start(row);
      out.appendBytes(argument.data(), start, (int) (argument.utf8End(row) - start));
      emitted = true;
    }
  }

  /**
   * Native {@code LEVENSHTEIN}: the edit distance over bytes by the two-row programme of {@code
   * levenshtein_function.cpp}; an empty operand gives the other's length.
   */
  public static long levenshtein(
      MemorySegment left,
      long leftStart,
      int leftLength,
      MemorySegment right,
      long rightStart,
      int rightLength,
      DistanceScratch scratch) {
    if (leftLength == 0 || rightLength == 0) {
      return (long) leftLength + rightLength;
    }
    int[] previous = scratch.previous(rightLength + 1);
    for (int j = 0; j <= rightLength; j++) {
      previous[j] = j;
    }
    for (int i = 0; i < leftLength; i++) {
      previous = scratch.previous(rightLength + 1);
      int[] current = scratch.current();
      current[0] = i + 1;
      byte l = left.get(ValueLayout.JAVA_BYTE, leftStart + i);
      for (int j = 0; j < rightLength; j++) {
        int substitution =
            previous[j] + (l == right.get(ValueLayout.JAVA_BYTE, rightStart + j) ? 0 : 1);
        current[j + 1] = Math.min(Math.min(previous[j + 1] + 1, current[j] + 1), substitution);
      }
      scratch.swap();
    }
    return scratch.previous(rightLength + 1)[rightLength];
  }

  /** Whether bytes {@code [start, start + length)} are valid UTF-8 ({@code DECODE}). */
  public static boolean validUtf8(MemorySegment data, long start, int length) {
    long end = start + length;
    for (long i = start; i < end; ) {
      int lead = at(data, i) & 0xFF;
      if (lead < 0x80) {
        i++;
        continue;
      }
      if (codePoint(data, i, end) < 0) {
        return false;
      }
      i += sequenceLength(lead);
    }
    return true;
  }
}
