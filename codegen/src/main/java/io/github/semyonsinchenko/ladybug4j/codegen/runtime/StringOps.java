package io.github.semyonsinchenko.ladybug4j.codegen.runtime;

import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.Validity;
import io.github.semyonsinchenko.ladybug4j.function.scalar.ScalarFunctions;
import io.github.semyonsinchenko.ladybug4j.function.string.AsciiVectorKernels;
import io.github.semyonsinchenko.ladybug4j.function.string.StringEncodingFact;
import io.github.semyonsinchenko.ladybug4j.function.string.StringKernelMetrics;
import io.github.semyonsinchenko.ladybug4j.function.string.StringKernelPolicy;
import io.github.semyonsinchenko.ladybug4j.function.string.StringKernels;
import io.github.semyonsinchenko.ladybug4j.function.string.Utf8Constant;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;

/**
 * The stage-08 byte-string semantics of generated stages. Per-row helpers are static: equality and
 * containment against a constant through {@link AsciiVectorKernels} or {@link StringKernels}, as
 * the batch's decision selects, and byte ordering through {@link ScalarFunctions#compareBytes}.
 * Equality first compares lengths from the offset buffer, so only candidates of the constant's
 * length are compared byte by byte.
 *
 * <p>An instance is the worker-local dispatcher: once per batch and node it asks the {@link
 * StringKernelPolicy} for a path from batch-level facts, as {@code StringMorselKernels} does, and
 * records the decision and the evaluated row counts in its {@link StringKernelMetrics}.
 *
 * <p>Lifetime: the static helpers are stateless; an instance is {@code WORKER_LOCAL}.
 */
public final class StringOps {

  /** The string-template ABI version; part of every cache key. */
  public static final int VERSION = 1;

  private static final ValueLayout.OfInt INT_LE =
      ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

  private final StringKernelPolicy policy;
  private final StringKernelPolicy.MachineFacts machine;
  private final StringKernelMetrics metrics = new StringKernelMetrics();

  public StringOps(StringKernelPolicy policy, StringKernelPolicy.MachineFacts machine) {
    if (policy == null || machine == null) {
      throw new IllegalArgumentException("policy and machine facts are required");
    }
    this.policy = policy;
    this.machine = machine;
  }

  /** The worker's string-kernel counters. */
  public StringKernelMetrics metrics() {
    return metrics;
  }

  /**
   * Decides the path of one equality or containment against {@code constant} over rows {@code [0,
   * end)} of an input whose producer declared {@code inputFact}, and records the decision. Reads
   * two offsets and, when the input may have nulls, a word-at-a-time validity count; never row
   * bytes.
   */
  public boolean vectorPath(
      StringKernelPolicy.Operation operation,
      MemorySegment offsets,
      MemorySegment validity,
      int base,
      boolean mayHaveNulls,
      int end,
      SelectionForm form,
      long selected,
      int domain,
      StringEncodingFact inputFact,
      Utf8Constant constant) {
    int nullPercent = 0;
    int meanLength = 0;
    if (end > 0) {
      if (mayHaveNulls) {
        long valid = Validity.countSetBits(validity, base, (long) base + end);
        nullPercent = (int) ((end - valid) * 100L / end);
      }
      long first = offsets.get(INT_LE, (long) base << 2) & 0xFFFFFFFFL;
      long last = offsets.get(INT_LE, ((long) base + end) << 2) & 0xFFFFFFFFL;
      meanLength = (int) ((last - first) / end);
    }
    int selectedPercent = domain == 0 ? 100 : (int) (selected * 100L / domain);
    StringKernelPolicy.Decision decision =
        policy.decide(
            machine,
            operation,
            meanLength,
            constant.length(),
            form,
            selectedPercent,
            nullPercent,
            inputFact,
            constant.encodingFact());
    metrics.recordDecision(decision);
    return decision.path() == StringKernelPolicy.Path.VECTOR;
  }

  /** Records one batch's evaluated rows of one node on {@code vector}'s path. */
  public void recordRows(boolean vector, long rows) {
    if (vector) {
      metrics.recordVectorRows(rows);
    } else {
      metrics.recordScalarRows(rows);
    }
  }

  /**
   * Whether two byte strings are equal: lengths first, then bytes on {@code vector}'s path. The
   * lengths come from the offset buffers, so only candidates of equal length are compared.
   */
  public static boolean equalsBytes(
      boolean vector,
      MemorySegment left,
      long leftStart,
      int leftLength,
      MemorySegment right,
      long rightStart,
      int rightLength) {
    if (leftLength != rightLength) {
      return false;
    }
    return vector
        ? AsciiVectorKernels.equals(
            left, leftStart, leftLength, right, rightStart, rightLength, null)
        : StringKernels.equals(left, leftStart, leftLength, right, rightStart, rightLength, null);
  }

  /** Whether {@code haystack} contains {@code needle}, on {@code vector}'s path. */
  public static boolean containsBytes(
      boolean vector,
      MemorySegment haystack,
      long haystackStart,
      int haystackLength,
      MemorySegment needle,
      long needleStart,
      int needleLength) {
    return vector
        ? AsciiVectorKernels.contains(
            haystack, haystackStart, haystackLength, needle, needleStart, needleLength, null)
        : StringKernels.contains(
            haystack, haystackStart, haystackLength, needle, needleStart, needleLength, null);
  }

  /** The native unsigned byte order of two byte strings: negative, zero, or positive. */
  public static int compareBytes(
      MemorySegment left,
      long leftStart,
      int leftLength,
      MemorySegment right,
      long rightStart,
      int rightLength) {
    return ScalarFunctions.compareBytes(
        left, leftStart, leftLength, right, rightStart, rightLength);
  }

  /**
   * The start of the value at buffer row {@code base + row}, checked as the scalar operand does.
   */
  public static long startAt(MemorySegment data, MemorySegment offsets, int base, int row) {
    return start(data, offsets, base, row);
  }

  /**
   * The length of the value at buffer row {@code base + row} whose start {@link #startAt} checked.
   */
  public static int lengthAt(MemorySegment offsets, int base, int row, long start) {
    return length(offsets, base, row, start);
  }

  /**
   * The start of the UTF-8 value at buffer row {@code base + row}, checked against its end, the
   * data region, and the {@code int} length range, as the scalar operand checks it.
   */
  static long start(MemorySegment data, MemorySegment offsets, int base, int row) {
    long index = (long) base + row;
    long start = offsets.get(INT_LE, index << 2) & 0xFFFFFFFFL;
    long end = offsets.get(INT_LE, (index + 1) << 2) & 0xFFFFFFFFL;
    if (start > end || end > data.byteSize() || end - start > Integer.MAX_VALUE) {
      throw new IllegalStateException(
          "UTF-8 offsets ["
              + start
              + ", "
              + end
              + ") of row "
              + row
              + " leave the "
              + data.byteSize()
              + "-byte data region");
    }
    return start;
  }

  static int length(MemorySegment offsets, int base, int row, long start) {
    long end = offsets.get(INT_LE, ((long) base + row + 1) << 2) & 0xFFFFFFFFL;
    return (int) (end - start);
  }
}
