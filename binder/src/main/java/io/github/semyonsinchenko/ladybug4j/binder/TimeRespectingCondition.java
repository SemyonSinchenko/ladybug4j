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
    Optional<String> declined) {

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

  /** {@code difference <comparison> bound}, with the bound in native interval form. */
  public record IntervalBound(Comparison comparison, BoundValue.IntervalValue bound) {
    public IntervalBound {
      Objects.requireNonNull(comparison, "comparison");
      Objects.requireNonNull(bound, "bound");
    }

    public String render() {
      return comparison.symbol() + " " + bound.render();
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
        rel, property, valueType, order, gap, window, conjuncts, Optional.of(reason));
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
