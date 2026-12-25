package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The deterministic record of one optimization: the statistics state, then every pass in order with
 * its status, whether it changed the plan, and one reason line per decision it took or declined. A
 * configured rule appears at its position with its origin and placement.
 *
 * <p>Lifetime: immutable diagnostics ({@code IMMUTABLE_PLAN}).
 */
public final class OptimizerTrace {

  /** Where a configured rule comes from. */
  public enum RuleOrigin {
    /** A built-in rule, off by default, switched on by name. */
    BUILT_IN_OPT_IN("opt-in rule"),
    /** A built-in rule on by default, not switched off. */
    BUILT_IN_DEFAULT("default rule"),
    /** A plugin rule object the database configuration registered or discovery found. */
    USER("user rule");

    private final String label;

    RuleOrigin(String label) {
      this.label = label;
    }

    /** The trace label. */
    public String label() {
      return label;
    }
  }

  /** The origin and placement of a configured rule. */
  public record Rule(RuleOrigin origin, OptimizerRule.Placement placement) {
    public Rule {
      Objects.requireNonNull(origin, "origin");
      Objects.requireNonNull(placement, "placement");
    }
  }

  /**
   * One pass of the sequence, 1-based {@code position}; {@code rule} is present for a configured
   * rule.
   */
  public record Entry(
      int position,
      String name,
      boolean nativePass,
      PassSequence.Status status,
      Optional<Rule> rule,
      boolean changed,
      List<String> reasons) {

    public Entry {
      Objects.requireNonNull(name, "name");
      Objects.requireNonNull(status, "status");
      Objects.requireNonNull(rule, "rule");
      reasons = List.copyOf(reasons);
    }
  }

  private final String statisticsState;
  private final List<Entry> entries;

  OptimizerTrace(String statisticsState, List<Entry> entries) {
    this.statisticsState = Objects.requireNonNull(statisticsState, "statisticsState");
    this.entries = List.copyOf(entries);
  }

  public String statisticsState() {
    return statisticsState;
  }

  public List<Entry> entries() {
    return entries;
  }

  /**
   * The statistics line, then {@code <n> <Name> IMPLEMENTED|PARTIAL|PLACEHOLDER changed|unchanged}
   * per pass and {@code <n> <Name> opt-in rule|user rule before|after <anchor> changed|unchanged}
   * per configured rule, each reason indented below its entry.
   */
  public String render() {
    StringBuilder out = new StringBuilder(statisticsState).append('\n');
    for (Entry entry : entries) {
      out.append(entry.position()).append(' ').append(entry.name()).append(' ');
      if (entry.rule().isPresent()) {
        Rule rule = entry.rule().get();
        out.append(rule.origin().label()).append(' ').append(rule.placement().render());
      } else {
        out.append(entry.status());
      }
      out.append(entry.changed() ? " changed" : " unchanged").append('\n');
      for (String reason : entry.reasons()) {
        out.append("    ").append(reason).append('\n');
      }
    }
    return out.toString();
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof OptimizerTrace that
        && statisticsState.equals(that.statisticsState)
        && entries.equals(that.entries);
  }

  @Override
  public int hashCode() {
    return 31 * statisticsState.hashCode() + entries.hashCode();
  }

  @Override
  public String toString() {
    return render();
  }
}
