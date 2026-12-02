package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Change 150: the recognized time-respecting conjuncts over the path of one recursive relationship,
 * {@code rel}. The binder never creates one; the planner's rewrite does, and attaches it to the
 * match clause. {@code order} relates each relationship's {@code property} value to the previous
 * one's ({@code next <order> previous}), {@code gap} bounds {@code next - previous}, and {@code
 * window} bounds {@code last - first}; at least one is present. {@code conjuncts} are the bound
 * conjuncts the condition stands for, in predicate order.
 *
 * <p>{@code declined}, when present, says why the conjuncts were not rewritten: they then stay in
 * the predicate, and the condition is kept only so {@code EXPLAIN} can say why.
 *
 * <p>{@code form} is what the extend's consumers read (change 150.1): the planner creates every
 * condition with {@link ResultForm#WALKS}, and the optimizer's result-form pass marks it once it
 * has proven the consumers insensitive to row multiplicity.
 *
 * <p>{@code orderedSteps} is set only by the opt-in optimizer rule {@code
 * TimeRespectingOrderedSteps} (change 161): the extend's steps may then read each bound node's
 * edges inside its range of the temporal adjacency.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public record TimeRespectingCondition(
    String rel,
    String property,
    LogicalTypeId valueType,
    Optional<Comparison> order,
    Optional<IntervalBound> gap,
    Optional<IntervalBound> window,
    List<BoundExpression> conjuncts,
    Optional<String> declined,
    ResultForm form,
    boolean orderedSteps) {

  /**
   * What the consumers of a rewritten extend read. {@code WALKS}: anything, so one row per walk.
   * {@code DISTINCT_ENDPOINTS}: a set of rows, so one row per passing state. {@code
   * DISTINCT_SOURCES}: a set of bound nodes, so one row per source.
   */
  public enum ResultForm {
    WALKS("walks"),
    DISTINCT_ENDPOINTS("distinct-endpoints"),
    DISTINCT_SOURCES("distinct-sources");

    private final String label;

    ResultForm(String label) {
      this.label = label;
    }

    /** The {@code EXPLAIN} label. */
    public String label() {
      return label;
    }
  }

  /** A comparison of a left value with a right value. */
  public enum Comparison {
    LESS("<"),
    LESS_EQUALS("<="),
    GREATER(">"),
    GREATER_EQUALS(">=");

    private final String symbol;

    Comparison(String symbol) {
      this.symbol = symbol;
    }

    public String symbol() {
      return symbol;
    }

    /** The comparison with its operands swapped: {@code a < b} is {@code b > a}. */
    public Comparison flipped() {
      return switch (this) {
        case LESS -> GREATER;
        case LESS_EQUALS -> GREATER_EQUALS;
        case GREATER -> LESS;
        case GREATER_EQUALS -> LESS_EQUALS;
      };
    }
  }

  /**
   * {@code difference <comparison> bound}. {@code bound} is a literal or a query parameter (change
   * 150.1) of the difference's type: an {@code INTERVAL} for {@code TIMESTAMP} values, an {@code
   * INT64} day count for {@code DATE} values. A parameter is read once per execution.
   */
  public record IntervalBound(Comparison comparison, BoundExpression bound) {
    public IntervalBound {
      Objects.requireNonNull(comparison, "comparison");
      Objects.requireNonNull(bound, "bound");
      boolean literal =
          bound instanceof BoundExpression.LiteralExpression constant
              && (constant.value() instanceof BoundValue.IntervalValue
                  || constant.value() instanceof BoundValue.IntegerValue);
      if (!literal && !(bound instanceof BoundExpression.ParameterExpression)) {
        throw new IllegalArgumentException("bound: an interval or integer literal, or a parameter");
      }
    }

    /** The literal value, or empty for a parameter. */
    public Optional<BoundValue> literal() {
      return bound instanceof BoundExpression.LiteralExpression constant
          ? Optional.of(constant.value())
          : Optional.empty();
    }

    /** The parameter, or empty for a literal. */
    public Optional<BoundExpression.ParameterExpression> parameter() {
      return bound instanceof BoundExpression.ParameterExpression parameter
          ? Optional.of(parameter)
          : Optional.empty();
    }

    public String render() {
      return comparison.symbol()
          + " "
          + literal().map(BoundValue::render).orElseGet(() -> "$" + parameter().get().name());
    }
  }

  public TimeRespectingCondition {
    Objects.requireNonNull(rel, "rel");
    Objects.requireNonNull(property, "property");
    Objects.requireNonNull(valueType, "valueType");
    Objects.requireNonNull(order, "order");
    Objects.requireNonNull(gap, "gap");
    Objects.requireNonNull(window, "window");
    conjuncts = List.copyOf(conjuncts);
    Objects.requireNonNull(declined, "declined");
    Objects.requireNonNull(form, "form");
    if (order.isEmpty() && gap.isEmpty() && window.isEmpty()) {
      throw new IllegalArgumentException("a time-respecting condition tests something");
    }
  }

  /** Whether the conjuncts were rewritten into the recursive extend. */
  public boolean applied() {
    return declined.isEmpty();
  }

  /** This condition declined for {@code reason}. */
  public TimeRespectingCondition decline(String reason) {
    return new TimeRespectingCondition(
        rel,
        property,
        valueType,
        order,
        gap,
        window,
        conjuncts,
        Optional.of(reason),
        form,
        orderedSteps);
  }

  /** This condition with the result form {@code marked}. */
  public TimeRespectingCondition withForm(ResultForm marked) {
    return new TimeRespectingCondition(
        rel, property, valueType, order, gap, window, conjuncts, declined, marked, orderedSteps);
  }

  /** This condition marked for ordered steps (change 161). */
  public TimeRespectingCondition withOrderedSteps() {
    return new TimeRespectingCondition(
        rel, property, valueType, order, gap, window, conjuncts, declined, form, true);
  }

  /** The {@code EXPLAIN} text: the state tuple and the tests, or why the rewrite declined. */
  public String render() {
    StringBuilder out = new StringBuilder(property).append(":");
    order.ifPresent(comparison -> out.append(" next ").append(comparison.symbol()).append(" prev"));
    gap.ifPresent(bound -> out.append(" gap ").append(bound.render()));
    window.ifPresent(bound -> out.append(" window ").append(bound.render()));
    declined.ifPresent(reason -> out.append(" declined: ").append(reason));
    return out.toString();
  }
}
