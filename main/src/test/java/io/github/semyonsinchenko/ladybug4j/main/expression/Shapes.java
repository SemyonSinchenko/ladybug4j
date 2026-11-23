package io.github.semyonsinchenko.ladybug4j.main.expression;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundValue;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.string.Utf8ConstantPool;
import io.github.semyonsinchenko.ladybug4j.parser.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RandomBatch;
import java.util.ArrayList;
import java.util.List;

/** Hand-built bound expression shapes over generated columns, for differential tests. */
final class Shapes {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();
  private static final SourceSpan SPAN = new SourceSpan(0, 1, 1, 0);
  private static final Utf8ConstantPool CONSTANTS = new Utf8ConstantPool();

  private Shapes() {}

  /** A property column {@code <variable>.<name>}; its unique name keys the generated rows. */
  static PropertyExpression column(String variable, String name, LogicalTypeId type) {
    return column(variable, name, LogicalType.of(type));
  }

  /** A property column of a complete type, such as a {@code DECIMAL(p, s)}. */
  static PropertyExpression column(String variable, String name, LogicalType type) {
    return new PropertyExpression(name, "_" + variable, variable, type, List.of(), null, SPAN);
  }

  static RandomBatch.Column generated(PropertyExpression column) {
    return new RandomBatch.Column(column.uniqueName(), column.type());
  }

  static LiteralExpression int64(long value) {
    return new LiteralExpression(
        "_lit_" + value,
        BoundValue.IntegerValue.int64(value),
        LogicalType.of(LogicalTypeId.INT64),
        null,
        SPAN);
  }

  /** A {@code DOUBLE} or {@code FLOAT} constant of {@code type}, {@code value} narrowed. */
  static LiteralExpression floating(LogicalTypeId type, double value) {
    BoundValue bound =
        type == LogicalTypeId.FLOAT
            ? new BoundValue.FloatValue((float) value)
            : new BoundValue.DoubleValue(value);
    return new LiteralExpression(
        "_" + type + "_" + Double.doubleToRawLongBits(value),
        bound,
        LogicalType.of(type),
        null,
        SPAN);
  }

  static LiteralExpression literalBool(boolean value) {
    return new LiteralExpression(
        "_lit_" + value, new BoundValue.BooleanValue(value), LogicalType.BOOL, null, SPAN);
  }

  static LiteralExpression date(int days) {
    return new LiteralExpression(
        "_date_" + days,
        new BoundValue.DateValue(days),
        LogicalType.of(LogicalTypeId.DATE),
        null,
        SPAN);
  }

  /** A timestamp constant of {@code type}, its count in the type's unit (change 124). */
  static LiteralExpression timestamp(LogicalTypeId type, long value) {
    return new LiteralExpression(
        "_ts_" + type + "_" + value,
        new BoundValue.TimestampValue(type, value),
        LogicalType.of(type),
        null,
        SPAN);
  }

  /** An {@code INTERVAL} constant of its three fields (change 144). */
  static LiteralExpression interval(int months, int days, long micros) {
    return new LiteralExpression(
        "_interval_" + months + "_" + days + "_" + micros,
        new BoundValue.IntervalValue(months, days, micros),
        LogicalType.of(LogicalTypeId.INTERVAL),
        null,
        SPAN);
  }

  static LiteralExpression string(String value) {
    return new LiteralExpression(
        "_str_" + value,
        new BoundValue.StringValue(CONSTANTS.encode(value)),
        LogicalType.of(LogicalTypeId.STRING),
        null,
        SPAN);
  }

  /** A call of the built-in {@code name}, resolved by its children's types. */
  static ScalarFunctionExpression call(String name, BoundExpression... children) {
    return call(name, null, children);
  }

  /**
   * A call of the built-in {@code name} with the result type the binder computes, as decimal
   * arithmetic has (change 123); a {@code null} result is the overload's return type.
   */
  static ScalarFunctionExpression call(
      String name, LogicalType result, BoundExpression... children) {
    List<LogicalTypeId> types = new ArrayList<>();
    for (BoundExpression child : children) {
      types.add(child.type().id());
    }
    FunctionOverload overload = REGISTRY.lookup(name).orElseThrow().matchScalar(types);
    ExpressionType expressionType =
        switch (name) {
          case "EQUALS",
              "NOT_EQUALS",
              "LESS_THAN",
              "LESS_THAN_EQUALS",
              "GREATER_THAN",
              "GREATER_THAN_EQUALS",
              "AND",
              "OR",
              "NOT",
              "IS_NULL",
              "IS_NOT_NULL" ->
              ExpressionType.valueOf(name);
          default -> ExpressionType.FUNCTION;
        };
    return new ScalarFunctionExpression(
        expressionType,
        overload,
        List.of(children),
        result != null ? result : LogicalType.of(overload.returnType()),
        !name.equals("IS_NOT_NULL") && !name.equals("IS_NULL"),
        null,
        SPAN);
  }

  /**
   * The binder's implicit or explicit cast of {@code child} to {@code target}: the {@code CAST}
   * overload of the two type IDs, or {@code child} itself when it already has the type.
   */
  static BoundExpression cast(BoundExpression child, LogicalType target) {
    if (child.type().equals(target)) {
      return child;
    }
    FunctionOverload overload =
        REGISTRY.lookup("CAST").orElseThrow().overloads().stream()
            .filter(
                o ->
                    o.parameterTypes().equals(List.of(child.type().id()))
                        && o.returnType() == target.id())
            .findFirst()
            .orElseThrow(() -> new IllegalArgumentException("no CAST to " + target));
    return new ScalarFunctionExpression(
        ExpressionType.FUNCTION, overload, List.of(child), target, true, null, SPAN);
  }

  /** A typed null literal. */
  static LiteralExpression nullOf(LogicalTypeId type) {
    return new LiteralExpression(
        "_null_" + type, new BoundValue.NullValue(), LogicalType.of(type), null, SPAN);
  }

  /** A searched CASE: {@code whensAndThens} alternate conditions and results. */
  static BoundExpression.CaseExpression caseOf(
      BoundExpression otherwise, BoundExpression... whensAndThens) {
    List<BoundExpression.CaseExpression.Alternative> alternatives = new ArrayList<>();
    for (int i = 0; i < whensAndThens.length; i += 2) {
      alternatives.add(
          new BoundExpression.CaseExpression.Alternative(whensAndThens[i], whensAndThens[i + 1]));
    }
    return new BoundExpression.CaseExpression(
        "_case_" + CASES.incrementAndGet(), alternatives, otherwise, otherwise.type(), null, SPAN);
  }

  private static final java.util.concurrent.atomic.AtomicInteger CASES =
      new java.util.concurrent.atomic.AtomicInteger();
}
