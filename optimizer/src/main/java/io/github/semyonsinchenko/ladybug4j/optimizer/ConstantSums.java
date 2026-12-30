package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.CaseExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import java.util.List;
import java.util.Set;

/**
 * Native {@code CountRelTableOptimizer}'s constant-{@code SUM} form ({@code isConstantSum}): a
 * keyless non-distinct {@code SUM} of one non-null numeric literal {@code c} is the row count times
 * {@code c}, so the relationship count can produce it. The count is an {@code INT64} {@code
 * COUNT(*)}, and a projection above it computes {@code CASE WHEN count = 0 THEN NULL ELSE
 * CAST(count AS T) * CAST(c AS T) END} under the sum's name, {@code T} being the sum's type, as
 * native writes it. Native writes {@code SUM(1)} straight from the count instead; the projection
 * gives the same value.
 *
 * <p>A literal of at most 64 bits keeps the product inside the {@code INT128} or {@code UINT128}
 * sum, as the running sum stays: a count below 2^63 times a value below 2^64 is below 2^127. Wider
 * literals are left alone, since their running sum and their product would overflow at different
 * places. A floating constant is multiplied as native multiplies it; the product may round
 * differently from a running sum of the same constant, whose order the engine does not fix either.
 */
final class ConstantSums {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();

  /** The literal types whose sum the count can produce. */
  private static final Set<LogicalTypeId> LITERAL_TYPES =
      Set.of(
          LogicalTypeId.INT8,
          LogicalTypeId.INT16,
          LogicalTypeId.INT32,
          LogicalTypeId.INT64,
          LogicalTypeId.UINT8,
          LogicalTypeId.UINT16,
          LogicalTypeId.UINT32,
          LogicalTypeId.UINT64,
          LogicalTypeId.FLOAT,
          LogicalTypeId.DOUBLE);

  private ConstantSums() {}

  /**
   * Whether {@code function} is a non-distinct {@code SUM} of a non-null literal of a type above.
   */
  static boolean isConstantSum(AggregateFunctionExpression function) {
    return function.overload().name().equals("SUM")
        && !function.distinct()
        && function.children().size() == 1
        && function.children().getFirst() instanceof LiteralExpression literal
        && !literal.isNull()
        && LITERAL_TYPES.contains(literal.type().id());
  }

  /** The {@code INT64} row count that stands for {@code sum}. */
  static AggregateFunctionExpression rowCount(AggregateFunctionExpression sum) {
    FunctionOverload countStar = null;
    for (FunctionOverload overload : REGISTRY.lookup("COUNT_STAR").orElseThrow().overloads()) {
      if (!overload.distinct()) {
        countStar = overload;
      }
    }
    if (countStar == null) {
      throw new IllegalStateException("no non-distinct COUNT_STAR");
    }
    return new AggregateFunctionExpression(
        sum.uniqueName() + "#count", countStar, List.of(), null, sum.span());
  }

  /**
   * {@code counted}, whose single row holds {@code count}, under a projection that turns the count
   * into {@code sum}'s value.
   */
  static LogicalOperator.Projection sumOver(
      LogicalOperator counted, AggregateFunctionExpression sum, AggregateFunctionExpression count) {
    LogicalType type = sum.type();
    BoundExpression constant = sum.children().getFirst();
    LiteralExpression zero =
        new LiteralExpression(
            sum.uniqueName() + "#zero",
            new BoundValue.IntegerValue(LogicalTypeId.INT64, 0),
            LogicalType.of(LogicalTypeId.INT64),
            null,
            sum.span());
    ScalarFunctionExpression empty =
        new ScalarFunctionExpression(
            ExpressionType.EQUALS,
            overload("EQUALS", List.of(LogicalTypeId.INT64, LogicalTypeId.INT64)),
            List.of(count, zero),
            LogicalType.of(LogicalTypeId.BOOL),
            false,
            null,
            sum.span());
    LiteralExpression nullSum =
        new LiteralExpression(
            sum.uniqueName() + "#null", new BoundValue.NullValue(), type, null, sum.span());
    ScalarFunctionExpression product =
        new ScalarFunctionExpression(
            ExpressionType.FUNCTION,
            overload("*", List.of(type.id(), type.id())),
            List.of(cast(count, type), cast(constant, type)),
            type,
            false,
            null,
            sum.span());
    CaseExpression value =
        new CaseExpression(
            sum.uniqueName(),
            List.of(new CaseExpression.Alternative(empty, nullSum)),
            product,
            type,
            null,
            sum.span());
    return new LogicalOperator.Projection(List.of(value), counted);
  }

  private static BoundExpression cast(BoundExpression expression, LogicalType type) {
    LogicalTypeId from = expression.type().id();
    if (from == type.id()) {
      return expression;
    }
    return ScalarFunctionExpression.castOf(
        expression,
        REGISTRY.integerCast(from, type.id()).orElseThrow(),
        type,
        "CAST(" + expression.uniqueName() + ", " + type + ")");
  }

  private static FunctionOverload overload(String name, List<LogicalTypeId> parameters) {
    for (FunctionOverload overload : REGISTRY.lookup(name).orElseThrow().overloads()) {
      if (overload.parameterTypes().equals(parameters)) {
        return overload;
      }
    }
    throw new IllegalStateException("no " + name + " over " + parameters);
  }
}
