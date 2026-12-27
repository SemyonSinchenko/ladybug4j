package io.github.semyonsinchenko.ladybug4j.processor.scan;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Validity;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ComparisonDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.RegexCache;
import io.github.semyonsinchenko.ladybug4j.function.kernel.RegexDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.StringDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.model.Utf8Constant;
import io.github.semyonsinchenko.ladybug4j.storage.model.StringRangePredicate;
import java.lang.foreign.MemorySegment;
import java.util.List;

/**
 * The byte-range form of a scan-predicate stage {@code s OP 'constant'} over one {@code STRING}
 * slot, where {@code OP} is {@code STARTS WITH}, {@code ENDS WITH}, {@code CONTAINS}, {@code =} or
 * {@code <>}, or {@code s =~ 'pattern'}: each value's stored bytes go straight to the operation's
 * kernel method, the one definition the evaluators call too. These kernels never raise (an invalid
 * pattern matches nothing) and propagate a null, so a null value never passes, as the stage's
 * evaluator decides.
 *
 * <p>Lifetime: worker-local; it keeps the constant's bytes, which the plan owns, and never the
 * borrowed value bytes. A regex form owns its worker's {@link RegexCache}, the compiled pattern and
 * match scratch the evaluator's kernel would keep.
 */
final class ByteRangePredicate implements StringRangePredicate {

  private enum Operation {
    STARTS_WITH,
    ENDS_WITH,
    CONTAINS,
    EQUALS,
    NOT_EQUALS,
    REGEX_FULL_MATCH
  }

  private final Operation operation;
  private final MemorySegment constant;
  private final int constantLength;
  private final RegexCache regex;

  private ByteRangePredicate(Operation operation, Utf8Constant constant) {
    this.operation = operation;
    this.constant = constant.bytes();
    this.constantLength = constant.length();
    this.regex = operation == Operation.REGEX_FULL_MATCH ? new RegexCache() : null;
  }

  /**
   * The byte-range form of {@code expression}, or null when it is not one function of a {@code
   * STRING} reference and a non-null {@code STRING} literal in an order the operation admits.
   */
  static ByteRangePredicate of(ExpressionDescription expression) {
    if (!(expression instanceof ExpressionDescription.Function function)
        || function.children().size() != 2) {
      return null;
    }
    Operation operation = operation(function.kernel().implementation());
    if (operation == null) {
      return null;
    }
    List<ExpressionDescription> children = function.children();
    Utf8Constant constant = stringConstant(children.get(0), children.get(1));
    boolean symmetric = operation == Operation.EQUALS || operation == Operation.NOT_EQUALS;
    if (constant == null && symmetric) {
      constant = stringConstant(children.get(1), children.get(0));
    }
    return constant == null ? null : new ByteRangePredicate(operation, constant);
  }

  /** The operation of a kernel with a byte-range form, or null; an open check, not a switch. */
  private static Operation operation(ScalarImplementation implementation) {
    if (implementation == ScalarImplementation.STARTS_WITH) {
      return Operation.STARTS_WITH;
    } else if (implementation == ScalarImplementation.ENDS_WITH) {
      return Operation.ENDS_WITH;
    } else if (implementation == ScalarImplementation.CONTAINS) {
      return Operation.CONTAINS;
    } else if (implementation == ScalarImplementation.EQUALS) {
      return Operation.EQUALS;
    } else if (implementation == ScalarImplementation.NOT_EQUALS) {
      return Operation.NOT_EQUALS;
    } else if (implementation == ScalarImplementation.REGEXP_FULL_MATCH) {
      return Operation.REGEX_FULL_MATCH;
    }
    return null;
  }

  /** The literal's constant when {@code value} is a STRING reference and it a non-null literal. */
  private static Utf8Constant stringConstant(
      ExpressionDescription value, ExpressionDescription literal) {
    if (value instanceof ExpressionDescription.Reference reference
        && reference.type() == LogicalTypeId.STRING
        && literal instanceof ExpressionDescription.Literal constant
        && constant.type() == LogicalTypeId.STRING
        && constant.value() instanceof Utf8Constant bytes) {
      return bytes;
    }
    return null;
  }

  @Override
  public int filter(
      MemorySegment bytes,
      long bytesStart,
      MemorySegment ranges,
      MemorySegment validity,
      long validityBase,
      int from,
      int to,
      int[] kept,
      int passing) {
    return switch (operation) {
      case STARTS_WITH ->
          startsWith(bytes, bytesStart, ranges, validity, validityBase, from, to, kept, passing);
      case ENDS_WITH ->
          endsWith(bytes, bytesStart, ranges, validity, validityBase, from, to, kept, passing);
      case CONTAINS ->
          contains(bytes, bytesStart, ranges, validity, validityBase, from, to, kept, passing);
      case EQUALS ->
          equalTo(bytes, bytesStart, ranges, validity, validityBase, from, to, kept, passing, true);
      case NOT_EQUALS ->
          equalTo(
              bytes, bytesStart, ranges, validity, validityBase, from, to, kept, passing, false);
      case REGEX_FULL_MATCH ->
          fullMatch(bytes, bytesStart, ranges, validity, validityBase, from, to, kept, passing);
    };
  }

  private static long start(MemorySegment ranges, int row) {
    return ranges.get(NativeLayouts.LE_LONG, (long) row * 16);
  }

  private static int length(MemorySegment ranges, int row, long start) {
    return (int) (ranges.get(NativeLayouts.LE_LONG, (long) row * 16 + 8) - start);
  }

  private int startsWith(
      MemorySegment bytes,
      long bytesStart,
      MemorySegment ranges,
      MemorySegment validity,
      long validityBase,
      int from,
      int to,
      int[] kept,
      int passing) {
    MemorySegment needle = constant;
    int needleLength = constantLength;
    for (int row = from; row < to; row++) {
      if (Validity.isValid(validity, validityBase + row)) {
        long start = start(ranges, row);
        int length = length(ranges, row, start);
        if (StringDefinitions.startsWith(
            bytes, start - bytesStart, length, needle, 0, needleLength)) {
          kept[passing++] = row;
        }
      }
    }
    return passing;
  }

  private int endsWith(
      MemorySegment bytes,
      long bytesStart,
      MemorySegment ranges,
      MemorySegment validity,
      long validityBase,
      int from,
      int to,
      int[] kept,
      int passing) {
    MemorySegment needle = constant;
    int needleLength = constantLength;
    for (int row = from; row < to; row++) {
      if (Validity.isValid(validity, validityBase + row)) {
        long start = start(ranges, row);
        int length = length(ranges, row, start);
        if (StringDefinitions.endsWith(
            bytes, start - bytesStart, length, needle, 0, needleLength)) {
          kept[passing++] = row;
        }
      }
    }
    return passing;
  }

  private int contains(
      MemorySegment bytes,
      long bytesStart,
      MemorySegment ranges,
      MemorySegment validity,
      long validityBase,
      int from,
      int to,
      int[] kept,
      int passing) {
    MemorySegment needle = constant;
    int needleLength = constantLength;
    for (int row = from; row < to; row++) {
      if (Validity.isValid(validity, validityBase + row)) {
        long start = start(ranges, row);
        int length = length(ranges, row, start);
        if (StringDefinitions.contains(
            bytes, start - bytesStart, length, needle, 0, needleLength)) {
          kept[passing++] = row;
        }
      }
    }
    return passing;
  }

  private int equalTo(
      MemorySegment bytes,
      long bytesStart,
      MemorySegment ranges,
      MemorySegment validity,
      long validityBase,
      int from,
      int to,
      int[] kept,
      int passing,
      boolean equal) {
    MemorySegment other = constant;
    int otherLength = constantLength;
    for (int row = from; row < to; row++) {
      if (Validity.isValid(validity, validityBase + row)) {
        long start = start(ranges, row);
        int length = length(ranges, row, start);
        if (ComparisonDefinitions.equalsString(
                bytes, start - bytesStart, length, other, 0, otherLength)
            == equal) {
          kept[passing++] = row;
        }
      }
    }
    return passing;
  }

  private int fullMatch(
      MemorySegment bytes,
      long bytesStart,
      MemorySegment ranges,
      MemorySegment validity,
      long validityBase,
      int from,
      int to,
      int[] kept,
      int passing) {
    MemorySegment pattern = constant;
    int patternLength = constantLength;
    RegexCache cache = regex;
    for (int row = from; row < to; row++) {
      if (Validity.isValid(validity, validityBase + row)) {
        long start = start(ranges, row);
        int length = length(ranges, row, start);
        if (RegexDefinitions.fullMatch(
            bytes, start - bytesStart, length, pattern, 0, patternLength, cache)) {
          kept[passing++] = row;
        }
      }
    }
    return passing;
  }
}
