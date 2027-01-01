package io.github.semyonsinchenko.ladybug4j.processor.testing;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LambdaExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ComparisonDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.DateDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ListDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.NestedDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.StringDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.TemporalDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FloatingText;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.function.scalar.ScalarFunctions;
import java.lang.foreign.MemorySegment;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The independent row-at-a-time reference evaluator: evaluates a bound expression on one row of
 * values with the per-value {@code function.scalar} semantics, never through the vector evaluators
 * or their kernels. It is test infrastructure - the oracle the vector evaluators are checked
 * against - not an execution path.
 *
 * <p>Values are {@code Long} ({@code INT64}), {@link Int} (every other integer type, {@code
 * SERIAL}, {@code INT128} and {@code UINT128} included, with its exact value), {@link BigDecimal}
 * ({@code DECIMAL(p, s)}, at scale {@code s}; the precision is the expression's type), {@code
 * Double} ({@code DOUBLE}), {@code Float} ({@code FLOAT}), {@link Date}, {@link Timestamp} (each
 * timestamp type, cast by {@link TemporalReference}), {@code Boolean}, {@link Str} (UTF-8 bytes),
 * {@link InternalId}, a {@code List} of such values ({@code LIST}, {@code ARRAY}, and a {@code
 * MAP}'s key-value structs), a {@code NestedTestValues.Struct} ({@code STRUCT}), a {@code
 * NestedTestValues.Union} ({@code UNION}), or {@code null}. List, struct, map and union functions
 * and their comparisons call the same per-value definitions as the generated kernels over one-row
 * vectors ({@link ListReference}). A row maps unique names to values; an expression whose unique
 * name is in the row is read, not evaluated, as native reads an expression already computed into
 * the schema.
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
   * A value of a timestamp type: its count since 1970-01-01 00:00:00 UTC in the type's unit (µs for
   * {@code TIMESTAMP} and {@code TIMESTAMP_TZ}, s, ms or ns for the others).
   */
  public record Timestamp(LogicalTypeId type, long value) {}

  /** An {@code INTERVAL} value by its three stored fields. */
  public record Interval(int months, int days, long micros) {}

  /**
   * A value of an integer type other than {@code INT64}: the type and the exact value. Its
   * arithmetic, comparison and casts are computed with {@link BigInteger} and an explicit range
   * check, independent of the kernel definitions.
   */
  public record Int(LogicalTypeId type, BigInteger value) {
    public Int {
      if (type == LogicalTypeId.INT64 || !inRange(type, value)) {
        throw new IllegalArgumentException(type + " cannot hold " + value);
      }
    }

    /** {@code value} as a value of {@code type}; {@code INT64} values are {@code Long}. */
    public static Object of(LogicalTypeId type, long value) {
      if (type == LogicalTypeId.INT64) {
        return value;
      }
      BigInteger exact =
          type == LogicalTypeId.UINT64
              ? new BigInteger(Long.toUnsignedString(value))
              : BigInteger.valueOf(value);
      return new Int(type, exact);
    }
  }

  /**
   * The outcome of evaluating one expression over a batch of rows in native order: every row's
   * value, or the first error and the index of the row it occurred at.
   */
  public record BatchOutcome(
      List<Object> values,
      int failedRow,
      BoundExpression failedNode,
      FunctionValueException failure) {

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
      case BoundValue.IntegerValue i -> Int.of(i.type(), i.value());
      case BoundValue.Int128Value i -> new Int(LogicalTypeId.INT128, new BigInteger(i.render()));
      case BoundValue.Uint128Value i -> new Int(LogicalTypeId.UINT128, new BigInteger(i.render()));
      case BoundValue.DecimalValue d -> new BigDecimal(d.render());
      case BoundValue.DoubleValue d -> d.value();
      case BoundValue.FloatValue f -> f.value();
      case BoundValue.DateValue d -> new Date(d.days());
      case BoundValue.TimestampValue t -> new Timestamp(t.type(), t.value());
      case BoundValue.IntervalValue i -> new Interval(i.months(), i.days(), i.micros());
      case BoundValue.StringValue s -> new Str(s.value().copyBytes());
      // A BLOB is its bytes and a UUID its stored INT128, as the kernels compare them.
      case BoundValue.BlobValue b -> new Str(b.value().copyBytes());
      case BoundValue.UuidValue u ->
          new Int(
              LogicalTypeId.INT128,
              BigInteger.valueOf(u.high())
                  .shiftLeft(64)
                  .or(
                      BigInteger.valueOf(u.low())
                          .and(BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE))));
      case BoundValue.StringListValue s -> {
        List<Object> values = new ArrayList<>(s.values().size());
        for (var text : s.values()) {
          values.add(new Str(text.copyBytes()));
        }
        yield values;
      }
      case BoundValue.ListValue list ->
          throw new UnsupportedOperationException("list parameter values: " + list.render());
    };
  }

  /**
   * Evaluates {@code expression} over a row keyed by unique name.
   *
   * @throws FunctionValueException for an unparsable date string, an arithmetic overflow or a zero
   *     divisor
   */
  public static Object evaluate(BoundExpression expression, Map<String, Object> row) {
    if (row.containsKey(expression.uniqueName())) {
      return row.get(expression.uniqueName());
    }
    return switch (expression) {
      case LiteralExpression literal -> literal(literal.value());
      case ScalarFunctionExpression function -> function(function, row);
      case BoundExpression.CaseExpression caseExpression -> {
        // Only the branch a row reaches is evaluated; a null WHEN is no match.
        BoundExpression branch = caseExpression.elseExpression();
        for (BoundExpression.CaseExpression.Alternative alternative :
            caseExpression.alternatives()) {
          if (Boolean.TRUE.equals(evaluate(alternative.when(), row))) {
            branch = alternative.then();
            break;
          }
        }
        yield evaluate(branch, row);
      }
      case BoundExpression.NodeExpression node -> {
        // Native PatternExpressionEvaluator: _ID, _LABEL, then every property; null with _ID.
        Object id = evaluate(node.internalId(), row);
        if (id == null) {
          yield null;
        }
        List<Object> fields = new ArrayList<>();
        fields.add(id);
        fields.add(evaluate(node.label(), row));
        for (BoundExpression.PropertyExpression property : node.properties()) {
          fields.add(evaluate(property, row));
        }
        yield new NestedTestValues.Struct(fields);
      }
      case BoundExpression.RelExpression rel -> {
        // _SRC and _DST are the stored endpoints' internal IDs, then _LABEL, _ID and properties.
        Object id = evaluate(rel.internalId(), row);
        if (id == null) {
          yield null;
        }
        List<Object> fields = new ArrayList<>();
        fields.add(
            row.get(rel.srcNodeName() + "." + BoundExpression.PropertyExpression.INTERNAL_ID));
        fields.add(
            row.get(rel.dstNodeName() + "." + BoundExpression.PropertyExpression.INTERNAL_ID));
        fields.add(evaluate(rel.label(), row));
        fields.add(id);
        for (BoundExpression.PropertyExpression property : rel.properties()) {
          if (property != rel.internalId() && !property.isInternalId()) {
            fields.add(evaluate(property, row));
          }
        }
        yield new NestedTestValues.Struct(fields);
      }
      case AggregateFunctionExpression aggregate ->
          throw new AssertionError("aggregate evaluated per row: " + aggregate.uniqueName());
      default -> throw new AssertionError("not in the row: " + expression.uniqueName());
    };
  }

  /**
   * Evaluates {@code expression} over {@code rows} in post order: each expression node, children
   * before parents and left to right, over the rows where it is needed. The first node that fails
   * on any of its rows reports its lowest failing row; otherwise every row's value is returned. All
   * rows must hold the same unique names. A {@code CASE}, an {@code AND} and an {@code OR} are one
   * node each whose children run inside it over their own rows: the later children of {@code AND}
   * only where the earlier ones left the result true or null, those of {@code OR} only where they
   * left it false or null.
   *
   * <p>A list lambda is one node whose body follows the same protocol per bounded child batch: the
   * selected parents' elements, in parent and element order, are cut into batches of {@link
   * #CHILD_BATCH} elements; within the first batch holding a failure, the first failing body node
   * reports its lowest failing element, and the lambda fails at that element's parent row. This
   * assumes at most {@link #CHILD_BATCH} parents per batch, as every production chunk holds.
   */
  public static BatchOutcome evaluateBatch(
      BoundExpression expression, List<Map<String, Object>> rows) {
    if (!rows.isEmpty()) {
      List<BoundExpression> order = new ArrayList<>();
      postOrder(expression, rows.get(0).keySet(), order);
      for (BoundExpression node : order) {
        if (isListLambda(node)) {
          BatchOutcome failed = lambdaBatch((ScalarFunctionExpression) node, rows);
          if (failed != null) {
            return failed;
          }
          continue;
        }
        if (node instanceof BoundExpression.CaseExpression caseExpression) {
          BatchOutcome failed = caseBatch(caseExpression, rows);
          if (failed != null) {
            return failed;
          }
          continue;
        }
        if (isShortCircuit(node)) {
          BatchOutcome failed = shortCircuitBatch((ScalarFunctionExpression) node, rows);
          if (failed != null) {
            return failed;
          }
          continue;
        }
        for (int i = 0; i < rows.size(); i++) {
          try {
            evaluate(node, rows.get(i));
          } catch (FunctionValueException failure) {
            return new BatchOutcome(null, i, node, failure);
          }
        }
      }
    }
    List<Object> values = new ArrayList<>(rows.size());
    for (Map<String, Object> row : rows) {
      values.add(evaluate(expression, row));
    }
    return new BatchOutcome(values, -1, null, null);
  }

  /**
   * The first failure of a {@code CASE} over {@code rows}, or {@code null}: each WHEN over the rows
   * no earlier WHEN matched, then its THEN over its matches, in alternative order, then the ELSE
   * over the rest, each by the batch protocol over its own rows.
   */
  private static BatchOutcome caseBatch(
      BoundExpression.CaseExpression caseExpression, List<Map<String, Object>> rows) {
    List<Integer> remaining = new ArrayList<>();
    for (int i = 0; i < rows.size(); i++) {
      remaining.add(i);
    }
    for (BoundExpression.CaseExpression.Alternative alternative : caseExpression.alternatives()) {
      BatchOutcome when = subBatch(alternative.when(), rows, remaining);
      if (when.failed()) {
        return when;
      }
      List<Integer> matched = new ArrayList<>();
      List<Integer> rest = new ArrayList<>();
      for (int j = 0; j < remaining.size(); j++) {
        (Boolean.TRUE.equals(when.values().get(j)) ? matched : rest).add(remaining.get(j));
      }
      BatchOutcome then = subBatch(alternative.then(), rows, matched);
      if (then.failed()) {
        return then;
      }
      remaining = rest;
    }
    BatchOutcome otherwise = subBatch(caseExpression.elseExpression(), rows, remaining);
    return otherwise.failed() ? otherwise : null;
  }

  /**
   * The first failure of an {@code AND} or an {@code OR} over {@code rows}, or {@code null}: each
   * child in order, by the batch protocol, over the rows the earlier children left undecided (not
   * false for {@code AND}, not true for {@code OR}).
   */
  private static BatchOutcome shortCircuitBatch(
      ScalarFunctionExpression function, List<Map<String, Object>> rows) {
    boolean and = function.overload().scalarImplementation() == ScalarImplementation.AND;
    List<Integer> undecided = new ArrayList<>();
    for (int i = 0; i < rows.size(); i++) {
      undecided.add(i);
    }
    for (BoundExpression child : function.children()) {
      BatchOutcome outcome = subBatch(child, rows, undecided);
      if (outcome.failed()) {
        return outcome;
      }
      List<Integer> rest = new ArrayList<>();
      for (int j = 0; j < undecided.size(); j++) {
        Object value = outcome.values().get(j);
        if (value == null || (Boolean) value == and) {
          rest.add(undecided.get(j));
        }
      }
      undecided = rest;
    }
    return null;
  }

  private static boolean isShortCircuit(BoundExpression expression) {
    return expression instanceof ScalarFunctionExpression function
        && (function.overload().scalarImplementation() == ScalarImplementation.AND
            || function.overload().scalarImplementation() == ScalarImplementation.OR);
  }

  /** {@link #evaluateBatch} over the rows at {@code indexes}, failures mapped back to them. */
  private static BatchOutcome subBatch(
      BoundExpression expression, List<Map<String, Object>> rows, List<Integer> indexes) {
    List<Map<String, Object>> subset = new ArrayList<>(indexes.size());
    for (int index : indexes) {
      subset.add(rows.get(index));
    }
    BatchOutcome outcome = evaluateBatch(expression, subset);
    return outcome.failed()
        ? new BatchOutcome(
            null, indexes.get(outcome.failedRow()), outcome.failedNode(), outcome.failure())
        : outcome;
  }

  /** The bounded child batch of a list lambda's body, in elements. */
  public static final int CHILD_BATCH = 2048;

  /** The first failure of a list lambda's body over {@code rows}, or {@code null}. */
  private static BatchOutcome lambdaBatch(
      ScalarFunctionExpression function, List<Map<String, Object>> rows) {
    LambdaExpression lambda = (LambdaExpression) function.children().get(1);
    List<Map<String, Object>> elements = new ArrayList<>();
    List<Integer> parents = new ArrayList<>();
    for (int i = 0; i < rows.size(); i++) {
      Object list = evaluate(function.children().getFirst(), rows.get(i));
      if (list == null) {
        continue;
      }
      for (Object element : (List<?>) list) {
        Map<String, Object> scope = new HashMap<>(rows.get(i));
        for (BoundExpression.VariableExpression variable : lambda.variables()) {
          scope.put(variable.uniqueName(), element);
        }
        elements.add(scope);
        parents.add(i);
      }
    }
    for (int start = 0; start < elements.size(); start += CHILD_BATCH) {
      int end = Math.min(elements.size(), start + CHILD_BATCH);
      BatchOutcome outcome = evaluateBatch(lambda.body(), elements.subList(start, end));
      if (outcome.failed()) {
        return new BatchOutcome(
            null,
            parents.get(start + outcome.failedRow()),
            outcome.failedNode(),
            outcome.failure());
      }
    }
    return null;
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
    // A list lambda is one node: its body runs per element inside it, over the element's bindings.
    // A CASE, an AND and an OR are one node too: their children run inside them over their own
    // rows.
    List<BoundExpression> children =
        isListLambda(expression)
            ? expression.children().subList(0, 1)
            : expression instanceof BoundExpression.CaseExpression || isShortCircuit(expression)
                ? List.of()
                : expression.children();
    for (BoundExpression child : children) {
      postOrder(child, inputs, out);
    }
    out.add(expression);
  }

  private static boolean isListLambda(BoundExpression expression) {
    return expression instanceof ScalarFunctionExpression function
        && function.overload().scalarImplementation().isListLambda();
  }

  /**
   * Native {@code list_transform}, {@code list_filter} and the quantifiers: null for a null list;
   * otherwise the body evaluated per element, in element order, with every lambda variable bound to
   * the element and the parent row's values in scope. A filter keeps the elements whose body is a
   * valid true; a quantifier applies its definitions to the counts of valid true and of null
   * bodies, and is null when its value is not known.
   */
  private static Object listLambda(ScalarFunctionExpression function, Map<String, Object> row) {
    Object list = evaluate(function.children().getFirst(), row);
    if (list == null) {
      return null;
    }
    LambdaExpression lambda = (LambdaExpression) function.children().get(1);
    ScalarImplementation implementation = function.overload().scalarImplementation();
    if (implementation.isQuantifier()) {
      long trues = 0;
      long nulls = 0;
      for (Object element : (List<?>) list) {
        Map<String, Object> scope = new HashMap<>(row);
        for (BoundExpression.VariableExpression variable : lambda.variables()) {
          scope.put(variable.uniqueName(), element);
        }
        Object body = evaluate(lambda.body(), scope);
        if (body == null) {
          nulls++;
        } else if (keeps(body)) {
          trues++;
        }
      }
      long size = ((List<?>) list).size();
      boolean known =
          switch (implementation) {
            case QUANTIFIER_ALL -> ListDefinitions.allKnown(trues, nulls, size);
            case QUANTIFIER_ANY -> ListDefinitions.anyKnown(trues, nulls, size);
            case QUANTIFIER_NONE -> ListDefinitions.noneKnown(trues, nulls, size);
            default -> ListDefinitions.singleKnown(trues, nulls, size);
          };
      if (!known) {
        return null;
      }
      return switch (implementation) {
        case QUANTIFIER_ALL -> ListDefinitions.all(trues, nulls, size);
        case QUANTIFIER_ANY -> ListDefinitions.any(trues, nulls, size);
        case QUANTIFIER_NONE -> ListDefinitions.none(trues, nulls, size);
        default -> ListDefinitions.single(trues, nulls, size);
      };
    }
    boolean filter = implementation == ScalarImplementation.LIST_FILTER;
    List<Object> out = new ArrayList<>();
    for (Object element : (List<?>) list) {
      Map<String, Object> scope = new HashMap<>(row);
      for (BoundExpression.VariableExpression variable : lambda.variables()) {
        scope.put(variable.uniqueName(), element);
      }
      Object value = evaluate(lambda.body(), scope);
      if (!filter) {
        out.add(value);
      } else if (keeps(value)) {
        out.add(element);
      }
    }
    return out;
  }

  /** {@code DATE} with {@code INT64} days, exact, failing outside the {@code DATE} range. */
  private static Object dateDays(ScalarFunctionExpression function, Map<String, Object> row) {
    Object left = evaluate(function.children().get(0), row);
    Object right = evaluate(function.children().get(1), row);
    if (left == null || right == null) {
      return null;
    }
    boolean add = function.overload().scalarImplementation() == ScalarImplementation.ADD;
    int days = left instanceof Date date ? date.days() : ((Date) right).days();
    long delta = left instanceof Date ? (Long) right : (Long) left;
    BigInteger exact =
        add
            ? BigInteger.valueOf(days).add(BigInteger.valueOf(delta))
            : BigInteger.valueOf(days).subtract(BigInteger.valueOf(delta));
    if (exact.bitLength() >= Integer.SIZE) {
      throw add
          ? TemporalDefinitions.addDateDaysFailure(days, delta)
          : TemporalDefinitions.subtractDateDaysFailure(days, delta);
    }
    return new Date(exact.intValue());
  }

  /**
   * Whether {@code implementation} is a cast to {@code STRING}, which {@link TextReference}
   * renders.
   */
  private static boolean rendersText(ScalarImplementation implementation) {
    return implementation == ScalarImplementation.CAST_TO_STRING
        || implementation == ScalarImplementation.DECIMAL_TO_TEXT
        || implementation == ScalarImplementation.DATE_TO_TEXT
        || implementation == ScalarImplementation.TIMESTAMP_TO_TEXT
        || implementation == ScalarImplementation.TIMESTAMP_TZ_TO_TEXT
        || implementation == ScalarImplementation.TIMESTAMP_NS_TO_TEXT
        || implementation == ScalarImplementation.TIMESTAMP_MS_TO_TEXT
        || implementation == ScalarImplementation.TIMESTAMP_SEC_TO_TEXT;
  }

  private static Object function(ScalarFunctionExpression function, Map<String, Object> row) {
    ScalarImplementation implementation = function.overload().scalarImplementation();
    if (implementation.isListLambda()) {
      return listLambda(function, row);
    }
    if (rendersText(implementation)) {
      Object operand = evaluate(function.children().getFirst(), row);
      return operand == null ? null : TextReference.render(operand);
    }
    if (implementation != ScalarImplementation.LABEL && ListReference.handles(function)) {
      List<Object> arguments = new ArrayList<>();
      for (BoundExpression child : function.children()) {
        arguments.add(evaluate(child, row));
      }
      return ListReference.evaluate(function, arguments);
    }
    if (TemporalFunctionReference.handles(implementation)) {
      List<Object> arguments = new ArrayList<>();
      for (BoundExpression child : function.children()) {
        Object argument = evaluate(child, row);
        if (argument == null) {
          return null;
        }
        arguments.add(argument);
      }
      return TemporalFunctionReference.evaluate(implementation, arguments, function.type().id());
    }
    if (MathReference.handles(implementation)) {
      List<Object> arguments = new ArrayList<>();
      for (BoundExpression child : function.children()) {
        Object argument = evaluate(child, row);
        if (argument == null) {
          return null;
        }
        arguments.add(argument);
      }
      return MathReference.evaluate(implementation, arguments);
    }
    if ((implementation == ScalarImplementation.ADD
            || implementation == ScalarImplementation.SUBTRACT)
        && function.type().id() == LogicalTypeId.DATE
        && function.children().stream().noneMatch(c -> c.type().id() == LogicalTypeId.INTERVAL)) {
      return dateDays(function, row);
    }
    switch (implementation) {
      case OFFSET -> {
        InternalId id = (InternalId) evaluate(function.children().getFirst(), row);
        return id == null ? null : NestedDefinitions.offset(id.tableId(), id.offset());
      }
      case LABEL -> {
        InternalId id = (InternalId) evaluate(function.children().getFirst(), row);
        List<?> labels = (List<?>) evaluate(function.children().get(1), row);
        if (id == null) {
          return null;
        }
        if (id.tableId() < 0 || id.tableId() >= labels.size()) {
          throw FunctionValueException.runtime(
              "LABEL table ID " + id.tableId() + " is outside the label list.");
        }
        return labels.get((int) id.tableId());
      }
      case AND -> {
        // Three-valued short-circuit: a later child is needed only while no child was false.
        byte result = ScalarFunctions.TRUE;
        for (BoundExpression child : function.children()) {
          result = ScalarFunctions.and(result, truth(evaluate(child, row)));
          if (result == ScalarFunctions.FALSE) {
            break;
          }
        }
        return result == ScalarFunctions.NULL ? null : result == ScalarFunctions.TRUE;
      }
      case OR -> {
        // Three-valued short-circuit: a later child is needed only while no child was true.
        byte result = ScalarFunctions.FALSE;
        for (BoundExpression child : function.children()) {
          result = ScalarFunctions.or(result, truth(evaluate(child, row)));
          if (result == ScalarFunctions.TRUE) {
            break;
          }
        }
        return result == ScalarFunctions.NULL ? null : result == ScalarFunctions.TRUE;
      }
      case NOT -> {
        byte result = ScalarFunctions.not(truth(evaluate(function.children().getFirst(), row)));
        return result == ScalarFunctions.NULL ? null : result == ScalarFunctions.TRUE;
      }
      case IS_NOT_NULL -> {
        return ScalarFunctions.isNotNull(evaluate(function.children().getFirst(), row) == null);
      }
      case IS_NULL -> {
        return ScalarFunctions.isNull(evaluate(function.children().getFirst(), row) == null);
      }
      case NEGATE -> {
        Object operand = evaluate(function.children().getFirst(), row);
        if (operand instanceof BigDecimal
            || operand instanceof Int integer && wide(integer.type())) {
          return ExactReference.negate(operand);
        }
        if (operand instanceof Int integer) {
          return negate(function.type().id(), integer.value());
        }
        if (operand instanceof Double floating) {
          return -floating;
        }
        if (operand instanceof Float floating) {
          return -floating;
        }
        return operand == null ? null : ScalarFunctions.negate((Long) operand);
      }
      case CAST_TO_INT64,
          CAST_TO_INT32,
          CAST_TO_INT16,
          CAST_TO_INT8,
          CAST_TO_UINT64,
          CAST_TO_UINT32,
          CAST_TO_UINT16,
          CAST_TO_UINT8,
          CAST_TO_DOUBLE,
          CAST_TO_FLOAT,
          CAST_TO_INT128,
          CAST_TO_UINT128,
          CAST_TO_DECIMAL,
          CAST_TO_BOOL -> {
        BoundExpression child = function.children().getFirst();
        Object operand = evaluate(child, row);
        if (operand == null) {
          return null;
        }
        return child.type().id() == LogicalTypeId.STRING
            ? TextReference.parse((Str) operand, function.type())
            : ExactReference.cast(operand, child.type(), function.type());
      }
      case CAST_TO_DATE,
          CAST_TO_TIMESTAMP,
          CAST_TO_TIMESTAMP_SEC,
          CAST_TO_TIMESTAMP_MS,
          CAST_TO_TIMESTAMP_NS,
          CAST_TO_TIMESTAMP_TZ -> {
        Object operand = evaluate(function.children().getFirst(), row);
        return operand == null ? null : TemporalReference.cast(operand, function.type().id());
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
    if ((left instanceof Double || left instanceof Float)
        && (implementation == ScalarImplementation.ADD
            || implementation == ScalarImplementation.SUBTRACT
            || implementation == ScalarImplementation.MULTIPLY
            || implementation == ScalarImplementation.DIVIDE
            || implementation == ScalarImplementation.MODULO
            || implementation == ScalarImplementation.POWER)) {
      return floatingArithmetic(implementation, left, right);
    }
    if (left instanceof Interval
        || right instanceof Interval
        || implementation == ScalarImplementation.DATE_DIFF
        || implementation == ScalarImplementation.TIMESTAMP_DIFF) {
      return IntervalReference.evaluate(implementation, left, right);
    }
    switch (implementation) {
      case ADD, SUBTRACT, MULTIPLY, DIVIDE, MODULO -> {
        if (left instanceof BigDecimal l) {
          return ExactReference.decimalArithmetic(
              implementation, function.type(), l, (BigDecimal) right);
        }
        if (left instanceof Int l && wide(l.type())) {
          return ExactReference.wideArithmetic(implementation, l, (Int) right);
        }
        // The overload's type defines the arithmetic: SERIAL + SERIAL is the INT64 overload.
        if (left instanceof Int || right instanceof Int) {
          return arithmetic(implementation, function.type().id(), exact(left), exact(right));
        }
        return ScalarFunctions.arithmetic(implementation, (Long) left, (Long) right);
      }
      default -> {}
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
      // A mismatched exact pair (an INT128 with a UINT128, or a decimal with another scale or with
      // a 128-bit integer) compares as exact numbers, independently of the kernels' scaled-integer
      // arithmetic.
      case Int l -> {
        int order =
            right instanceof BigDecimal r
                ? new BigDecimal(l.value()).compareTo(r)
                : l.value().compareTo(((Int) right).value());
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
      case BigDecimal l -> {
        int order =
            right instanceof Int r
                ? l.compareTo(new BigDecimal(r.value()))
                : l.compareTo((BigDecimal) right);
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
      case Double l -> floatingCompare(implementation, l, (Double) right);
      case Float l -> floatingCompare(implementation, l, (Float) right);
      case Date d -> ScalarFunctions.compareDate(implementation, d.days(), ((Date) right).days());
      // Both operands have one timestamp type: the binder casts them to the common type.
      case Timestamp t -> {
        int order = Long.compare(t.value(), ((Timestamp) right).value());
        yield switch (implementation) {
          case EQUALS -> order == 0;
          case NOT_EQUALS -> order != 0;
          case LESS_THAN -> order < 0;
          case LESS_THAN_EQUALS -> order <= 0;
          case GREATER_THAN -> order > 0;
          case GREATER_THAN_EQUALS -> order >= 0;
          default -> throw new AssertionError(implementation + " over timestamps");
        };
      }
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

  // Integer widths other than INT64, with BigInteger arithmetic and explicit range checks.

  private static boolean wide(LogicalTypeId type) {
    return type == LogicalTypeId.INT128 || type == LogicalTypeId.UINT128;
  }

  static boolean unsignedType(LogicalTypeId type) {
    return type.name().startsWith("UINT");
  }

  static int bits(LogicalTypeId type) {
    return type.physicalType().width() * 8;
  }

  static BigInteger min(LogicalTypeId type) {
    return unsignedType(type) ? BigInteger.ZERO : BigInteger.ONE.shiftLeft(bits(type) - 1).negate();
  }

  static BigInteger max(LogicalTypeId type) {
    return (unsignedType(type)
            ? BigInteger.ONE.shiftLeft(bits(type))
            : BigInteger.ONE.shiftLeft(bits(type) - 1))
        .subtract(BigInteger.ONE);
  }

  static boolean inRange(LogicalTypeId type, BigInteger value) {
    return value.compareTo(min(type)) >= 0 && value.compareTo(max(type)) <= 0;
  }

  /** Native's range name: SERIAL values are INT64 values. */
  static String rangeName(LogicalTypeId type) {
    return type == LogicalTypeId.SERIAL ? "INT64" : type.name();
  }

  static BigInteger exact(Object value) {
    return value instanceof Int integer ? integer.value() : BigInteger.valueOf((Long) value);
  }

  static Object integer(LogicalTypeId type, BigInteger value) {
    return type == LogicalTypeId.INT64 ? (Object) value.longValueExact() : new Int(type, value);
  }

  private static Object arithmetic(
      ScalarImplementation operator, LogicalTypeId type, BigInteger l, BigInteger r) {
    String symbol;
    BigInteger result;
    switch (operator) {
      case ADD -> {
        symbol = "+";
        result = l.add(r);
      }
      case SUBTRACT -> {
        symbol = "-";
        result = l.subtract(r);
      }
      case MULTIPLY -> {
        symbol = "*";
        result = l.multiply(r);
      }
      case DIVIDE, MODULO -> {
        boolean divide = operator == ScalarImplementation.DIVIDE;
        symbol = divide ? "/" : "%";
        if (r.signum() == 0) {
          throw FunctionValueException.runtime(divide ? "Divide by zero." : "Modulo by zero.");
        }
        // Truncating division with the dividend's sign, as BigInteger computes it; a signed
        // minimum over -1 overflows for both operators.
        result =
            l.equals(min(type)) && r.equals(BigInteger.ONE.negate()) && !unsignedType(type)
                ? max(type).add(BigInteger.ONE)
                : divide ? l.divide(r) : l.remainder(r);
      }
      default -> throw new AssertionError(operator);
    }
    if (!inRange(type, result)) {
      // Native's UINT64 multiplication swaps its operands so the smaller comes first.
      boolean swap =
          type == LogicalTypeId.UINT64
              && operator == ScalarImplementation.MULTIPLY
              && l.compareTo(r) > 0;
      throw FunctionValueException.overflow(
          "Value "
              + (swap ? r : l)
              + " "
              + symbol
              + " "
              + (swap ? l : r)
              + " is not within "
              + rangeName(type)
              + " range.");
    }
    return integer(type, result);
  }

  private static Object negate(LogicalTypeId type, BigInteger operand) {
    BigInteger result = operand.negate();
    if (unsignedType(type) && result.signum() != 0) {
      // Unsigned negation fails as 0 - x does; native wraps.
      throw FunctionValueException.overflow(
          "Value 0 - " + operand + " is not within " + rangeName(type) + " range.");
    }
    if (!inRange(type, result)) {
      throw FunctionValueException.overflow(
          "Value " + operand + " cannot be negated within " + rangeName(type) + " range.");
    }
    return integer(type, result);
  }

  static Object cast(Object operand, LogicalTypeId target) {
    if (target == LogicalTypeId.DOUBLE) {
      return operand instanceof Double
          ? operand
          : operand instanceof Float f
              ? (double) f
              : new BigDecimal(exactOrDecimal(operand)).doubleValue();
    }
    if (target == LogicalTypeId.FLOAT) {
      // Native narrows a DOUBLE with one rounding; an integer converts with one rounding too.
      return operand instanceof Double d
          ? (float) (double) d
          : operand instanceof Float f ? f : new BigDecimal(exactOrDecimal(operand)).floatValue();
    }
    if (operand instanceof Double || operand instanceof Float) {
      double source = ((Number) operand).doubleValue();
      // Half-even rounding, then the range check of the rounded value (native
      // checks the unrounded value) and of a rounded value at max.
      boolean fails = !Double.isFinite(source);
      BigInteger rounded = null;
      if (!fails) {
        rounded =
            new BigDecimal(source)
                .setScale(0, java.math.RoundingMode.HALF_EVEN)
                .toBigIntegerExact();
        fails = !inRange(target, rounded);
      }
      if (fails) {
        throw FunctionValueException.overflow(
            "Value "
                + FloatingText.fixed(source)
                + " is not within "
                + rangeName(target)
                + " range");
      }
      return integer(target, rounded);
    }
    BigInteger value = exact(operand);
    if (!inRange(target, value)) {
      throw FunctionValueException.overflow(
          "Value " + value + " is not within " + rangeName(target) + " range");
    }
    return integer(target, value);
  }

  private static BigInteger exactOrDecimal(Object value) {
    return value instanceof BigInteger wide ? wide : exact(value);
  }

  // FLOAT and DOUBLE, from IEEE primitives, independent of the definitions: x86-64 propagates the
  // left NaN of two, quieted; fmod and pow follow C. Comparisons are plain IEEE, so a NaN operand
  // makes every ordered comparison false (native's negated < and <= are not copied).

  private static boolean floatingCompare(ScalarImplementation operator, double l, double r) {
    return switch (operator) {
      case EQUALS -> l == r;
      case NOT_EQUALS -> l != r;
      case LESS_THAN -> l < r;
      case LESS_THAN_EQUALS -> l <= r;
      case GREATER_THAN -> l > r;
      case GREATER_THAN_EQUALS -> l >= r;
      default -> throw new AssertionError(operator);
    };
  }

  private static Object floatingArithmetic(
      ScalarImplementation operator, Object left, Object right) {
    if (left instanceof Float l) {
      float r = (Float) right;
      if (Float.isNaN(l) || Float.isNaN(r)) {
        float nan =
            Float.isNaN(l)
                    && (!Float.isNaN(r)
                        || Float.floatToRawIntBits(l) >= 0
                        || operator != ScalarImplementation.MODULO)
                ? l
                : r;
        return Float.intBitsToFloat(Float.floatToRawIntBits(nan) | 0x00400000);
      }
      return switch (operator) {
        case ADD -> l + r;
        case SUBTRACT -> l - r;
        case MULTIPLY -> l * r;
        case DIVIDE -> l / r;
        case MODULO -> Float.isInfinite(l) || r == 0 ? Float.intBitsToFloat(0xffc00000) : l % r;
        default -> throw new AssertionError(operator);
      };
    }
    double l = (Double) left;
    double r = (Double) right;
    if (operator == ScalarImplementation.POWER) {
      if (r == 0 || l == 1 || (l == -1 && Double.isInfinite(r))) {
        return 1.0;
      }
      if (Double.isNaN(l)) {
        boolean odd =
            !Double.isNaN(r)
                && Math.abs(r) < 0x1p53
                && r == Math.rint(r)
                && Math.rint(r / 2) != r / 2;
        long bits = Double.doubleToRawLongBits(l) | 0x0008000000000000L;
        return Double.longBitsToDouble(odd ? bits & Long.MAX_VALUE : bits);
      }
      if (Double.isNaN(r)) {
        return Double.longBitsToDouble(Double.doubleToRawLongBits(r) | 0x0008000000000000L);
      }
      double result = StrictMath.pow(l, r);
      return Double.isNaN(result) ? Double.longBitsToDouble(0xfff8000000000000L) : result;
    }
    if (Double.isNaN(l) || Double.isNaN(r)) {
      double nan =
          Double.isNaN(l)
                  && (!Double.isNaN(r)
                      || Double.doubleToRawLongBits(l) >= 0
                      || operator != ScalarImplementation.MODULO)
              ? l
              : r;
      return Double.longBitsToDouble(Double.doubleToRawLongBits(nan) | 0x0008000000000000L);
    }
    return switch (operator) {
      case ADD -> l + r;
      case SUBTRACT -> l - r;
      case MULTIPLY -> l * r;
      case DIVIDE -> l / r;
      case MODULO ->
          Double.isInfinite(l) || r == 0 ? Double.longBitsToDouble(0xfff8000000000000L) : l % r;
      default -> throw new AssertionError(operator);
    };
  }

  private static byte truth(Object value) {
    return value == null
        ? ScalarFunctions.NULL
        : (Boolean) value ? ScalarFunctions.TRUE : ScalarFunctions.FALSE;
  }
}
