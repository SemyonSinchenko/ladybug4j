package io.github.semyonsinchenko.ladybug4j.main.planner;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundValue;
import io.github.semyonsinchenko.ladybug4j.function.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.scalar.DateParser;
import io.github.semyonsinchenko.ladybug4j.function.scalar.ScalarFunctions;
import io.github.semyonsinchenko.ladybug4j.function.string.StringKernels;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryGraph.InternalId;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;

/**
 * Row-at-a-time values and expression evaluation for the test interpreter and the naive matcher.
 * Values are {@code Long} (INT64), {@link Date}, {@code Boolean}, {@link Str} (UTF-8 bytes), {@link
 * InternalId}, or {@code null}; comparisons, {@code AND}, {@code CONTAINS}, and {@code IS_NOT_NULL}
 * use the {@code function.scalar} semantics.
 */
final class RowValues {

  /** A byte string with value equality, so rows can be grouped and compared. */
  record Str(byte[] bytes) {
    @Override
    public boolean equals(Object other) {
      return other instanceof Str that && Arrays.equals(bytes, that.bytes);
    }

    @Override
    public int hashCode() {
      return Arrays.hashCode(bytes);
    }

    @Override
    public String toString() {
      return new String(bytes, StandardCharsets.UTF_8);
    }
  }

  /** A {@code DATE} day count. */
  record Date(int days) {}

  private RowValues() {}

  /** Normalizes a hand-written value: strings become byte strings. */
  static Object of(Object value) {
    return value instanceof String text ? new Str(text.getBytes(StandardCharsets.UTF_8)) : value;
  }

  static Object literal(BoundValue value) {
    return switch (value) {
      case BoundValue.NullValue ignored -> null;
      case BoundValue.BooleanValue b -> b.value();
      case BoundValue.Int64Value i -> i.value();
      case BoundValue.DateValue d -> new Date(d.days());
      case BoundValue.StringValue s -> new Str(s.value().copyBytes());
    };
  }

  /** Evaluates {@code expression} over a row keyed by unique name. */
  static Object evaluate(BoundExpression expression, Map<String, Object> row) {
    if (row.containsKey(expression.uniqueName())) {
      return row.get(expression.uniqueName());
    }
    return switch (expression) {
      case LiteralExpression literal -> literal(literal.value());
      case ScalarFunctionExpression function -> function(function, row);
      case AggregateFunctionExpression aggregate ->
          throw new AssertionError("aggregate evaluated per row: " + aggregate.uniqueName());
      default -> throw new AssertionError("not in the row: " + expression.uniqueName());
    };
  }

  private static Object function(ScalarFunctionExpression function, Map<String, Object> row) {
    ScalarImplementation implementation = function.overload().scalarImplementation();
    switch (implementation) {
      case AND -> {
        byte result = ScalarFunctions.TRUE;
        for (BoundExpression child : function.children()) {
          result = ScalarFunctions.and(result, truth(evaluate(child, row)));
        }
        return result == ScalarFunctions.NULL ? null : result == ScalarFunctions.TRUE;
      }
      case IS_NOT_NULL -> {
        return ScalarFunctions.isNotNull(evaluate(function.children().getFirst(), row) == null);
      }
      case TO_DATE -> {
        Object text = evaluate(function.children().getFirst(), row);
        return text == null ? null : new Date(DateParser.parse(((Str) text).bytes()));
      }
      default -> {}
    }
    Object left = evaluate(function.children().get(0), row);
    Object right = evaluate(function.children().get(1), row);
    if (left == null || right == null) {
      return null;
    }
    if (implementation == ScalarImplementation.CONTAINS) {
      MemorySegment haystack = MemorySegment.ofArray(((Str) left).bytes());
      MemorySegment needle = MemorySegment.ofArray(((Str) right).bytes());
      return StringKernels.contains(
          haystack, 0, (int) haystack.byteSize(), needle, 0, (int) needle.byteSize(), null);
    }
    return switch (left) {
      case Long l -> ScalarFunctions.compareInt64(implementation, l, (Long) right);
      case Date d -> ScalarFunctions.compareDate(implementation, d.days(), ((Date) right).days());
      case Boolean b -> ScalarFunctions.compareBool(implementation, b, (Boolean) right);
      case Str s -> {
        byte[] r = ((Str) right).bytes();
        int order =
            ScalarFunctions.compareBytes(
                MemorySegment.ofArray(s.bytes()),
                s.bytes().length,
                MemorySegment.ofArray(r),
                r.length);
        yield switch (implementation) {
          case EQUALS -> order == 0;
          case NOT_EQUALS -> order != 0;
          case LESS_THAN -> order < 0;
          case LESS_THAN_EQUALS -> order <= 0;
          case GREATER_THAN -> order > 0;
          case GREATER_THAN_EQUALS -> order >= 0;
          default -> throw new AssertionError(implementation);
        };
      }
      case InternalId id -> {
        InternalId other = (InternalId) right;
        yield ScalarFunctions.compareInternalId(
            implementation, id.tableId(), id.offset(), other.tableId(), other.offset());
      }
      default -> throw new AssertionError("unsupported value " + left);
    };
  }

  private static byte truth(Object value) {
    return value == null
        ? ScalarFunctions.NULL
        : (Boolean) value ? ScalarFunctions.TRUE : ScalarFunctions.FALSE;
  }

  /** Whether a predicate value keeps a row: only a valid {@code true}. */
  static boolean keeps(Object value) {
    return Boolean.TRUE.equals(value);
  }
}
