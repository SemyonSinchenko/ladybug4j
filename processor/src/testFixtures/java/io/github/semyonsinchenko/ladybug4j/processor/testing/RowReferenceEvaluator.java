package io.github.semyonsinchenko.ladybug4j.processor.testing;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundValue;
import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.function.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ComparisonDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.DateDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;
import io.github.semyonsinchenko.ladybug4j.function.kernel.StringDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionConversionException;
import io.github.semyonsinchenko.ladybug4j.function.scalar.ScalarFunctions;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The independent row-at-a-time reference evaluator: evaluates a bound expression on one row of
 * values with the per-value {@code function.scalar} semantics, never through the vector evaluators
 * or their kernels. It is test infrastructure - the oracle the vector evaluators are checked
 * against - not an execution path.
 *
 * <p>Values are {@code Long} ({@code INT64}), {@link Date}, {@code Boolean}, {@link Str} (UTF-8
 * bytes), {@link InternalId}, or {@code null}. A row maps unique names to values; an expression
 * whose unique name is in the row is read, not evaluated, as native reads an expression already
 * computed into the schema.
 */
public final class RowReferenceEvaluator {

  /** A byte string with value equality, so rows can be grouped and compared. */
  public record Str(byte[] bytes) {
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
  public record Date(int days) {}

  /**
   * The outcome of evaluating one expression over a batch of rows in native order: every row's
   * value, or the first error and the index of the row it occurred at.
   */
  public record BatchOutcome(
      List<Object> values, int failedRow, FunctionConversionException failure) {

    public boolean failed() {
      return failure != null;
    }
  }

  private RowReferenceEvaluator() {}

  /** Normalizes a hand-written value: strings become byte strings. */
  public static Object of(Object value) {
    return value instanceof String text ? new Str(text.getBytes(StandardCharsets.UTF_8)) : value;
  }

  /** The row value of a bound constant. */
  public static Object literal(BoundValue value) {
    return switch (value) {
      case BoundValue.NullValue ignored -> null;
      case BoundValue.BooleanValue b -> b.value();
      case BoundValue.Int64Value i -> i.value();
      case BoundValue.Int128Value i -> new BigInteger(i.render());
      case BoundValue.DateValue d -> new Date(d.days());
      case BoundValue.StringValue s -> new Str(s.value().copyBytes());
    };
  }

  /**
   * Evaluates {@code expression} over a row keyed by unique name.
   *
   * @throws FunctionConversionException for an unparsable date string
   */
  public static Object evaluate(BoundExpression expression, Map<String, Object> row) {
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

  /**
   * Evaluates {@code expression} over {@code rows} in native order (design D6 of stage 18): each
   * expression node, children before parents and left to right, over every row in order. The first
   * node that fails on any row reports its lowest failing row; otherwise every row's value is
   * returned. All rows must hold the same unique names.
   */
  public static BatchOutcome evaluateBatch(
      BoundExpression expression, List<Map<String, Object>> rows) {
    if (!rows.isEmpty()) {
      List<BoundExpression> order = new ArrayList<>();
      postOrder(expression, rows.get(0).keySet(), order);
      for (BoundExpression node : order) {
        for (int i = 0; i < rows.size(); i++) {
          try {
            evaluate(node, rows.get(i));
          } catch (FunctionConversionException failure) {
            return new BatchOutcome(null, i, failure);
          }
        }
      }
    }
    List<Object> values = new ArrayList<>(rows.size());
    for (Map<String, Object> row : rows) {
      values.add(evaluate(expression, row));
    }
    return new BatchOutcome(values, -1, null);
  }

  /** Whether a predicate value keeps a row: only a valid {@code true}. */
  public static boolean keeps(Object value) {
    return Boolean.TRUE.equals(value);
  }

  private static void postOrder(
      BoundExpression expression, Set<String> inputs, List<BoundExpression> out) {
    if (inputs.contains(expression.uniqueName())) {
      return;
    }
    for (BoundExpression child : expression.children()) {
      postOrder(child, inputs, out);
    }
    out.add(expression);
  }

  private static Object function(ScalarFunctionExpression function, Map<String, Object> row) {
    ScalarImplementation implementation = function.overload().scalarImplementation();
    switch (implementation) {
      case AND -> {
        // Every child is evaluated, as native does: no short-circuit.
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
        if (text == null) {
          return null;
        }
        byte[] bytes = ((Str) text).bytes();
        MemorySegment segment = MemorySegment.ofArray(bytes);
        ErrorSink errors = new ErrorSink();
        int days = DateDefinitions.toDate(segment, 0, bytes.length, errors);
        if (errors.takeFailure()) {
          throw DateDefinitions.toDateFailure(segment, 0, bytes.length);
        }
        return new Date(days);
      }
      default -> {}
    }
    Object left = evaluate(function.children().get(0), row);
    Object right = evaluate(function.children().get(1), row);
    if (left == null || right == null) {
      return null;
    }
    if (implementation == ScalarImplementation.CONTAINS) {
      byte[] haystack = ((Str) left).bytes();
      byte[] needle = ((Str) right).bytes();
      return StringDefinitions.contains(
          MemorySegment.ofArray(haystack),
          0,
          haystack.length,
          MemorySegment.ofArray(needle),
          0,
          needle.length);
    }
    return switch (left) {
      case Long l -> ScalarFunctions.compareInt64(implementation, l, (Long) right);
      case Date d -> ScalarFunctions.compareDate(implementation, d.days(), ((Date) right).days());
      case Boolean b -> ScalarFunctions.compareBool(implementation, b, (Boolean) right);
      case Str s -> {
        byte[] l = s.bytes();
        byte[] r = ((Str) right).bytes();
        MemorySegment ls = MemorySegment.ofArray(l);
        MemorySegment rs = MemorySegment.ofArray(r);
        yield switch (implementation) {
          case EQUALS -> ComparisonDefinitions.equalsString(ls, 0, l.length, rs, 0, r.length);
          case NOT_EQUALS ->
              ComparisonDefinitions.notEqualsString(ls, 0, l.length, rs, 0, r.length);
          case LESS_THAN -> ComparisonDefinitions.lessThanString(ls, 0, l.length, rs, 0, r.length);
          case LESS_THAN_EQUALS ->
              ComparisonDefinitions.lessThanEqualsString(ls, 0, l.length, rs, 0, r.length);
          case GREATER_THAN ->
              ComparisonDefinitions.greaterThanString(ls, 0, l.length, rs, 0, r.length);
          case GREATER_THAN_EQUALS ->
              ComparisonDefinitions.greaterThanEqualsString(ls, 0, l.length, rs, 0, r.length);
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
}
