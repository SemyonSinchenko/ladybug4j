package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import java.util.Objects;

/**
 * One optimizer rewrite rule that a database configuration adds to the default pass sequence
 * (change 161): a built-in opt-in rule switched on by name, or a user rule registered as an object
 * through {@link OptimizerRules}. A rule runs right before or right after a named pass of the
 * default sequence, its {@link Placement#anchor() anchor}, and every validation checkpoint still
 * runs at its position, so a rule's plan is validated like a pass's.
 *
 * <p>A rule maps a plan root to a plan root without mutating anything; it changed the plan exactly
 * when it returns a different root, since copy-on-write rewrites keep untouched trees identical. It
 * reads only the plan and its {@link RuleContext}, never storage, memory or execution state. A rule
 * that throws fails the query with a planner error naming the rule, with the failure as its cause.
 * Built-in rules preserve results; user rules are not held to that, and the trace discloses them.
 *
 * <p>Unstable: this interface, its context, and the {@link LogicalOperator} records it rewrites
 * change with the engine like every other API of this 0.0.0.x project.
 *
 * <p>Lifetime: rule objects are stateless immutable configuration ({@code IMMUTABLE_PLAN}) and may
 * run on several threads at once.
 */
public interface OptimizerRule {

  /**
   * The rule's name in the trace and in the configuration: unique among the configured rules, and
   * never the name of a pass of the default sequence.
   */
  String name();

  /** Where the rule runs in the default sequence. */
  Placement placement();

  /**
   * The rewritten {@code root}. Decisions taken or declined are reported through {@link
   * RuleContext#reason}.
   */
  LogicalOperator apply(LogicalOperator root, RuleContext context);

  /**
   * A version string of the rule's behaviour, part of the identity of the configured rule set;
   * empty by default.
   */
  default String version() {
    return "";
  }

  /**
   * Where an {@link OptimizerRule} runs (change 161): right before or right after {@code anchor},
   * the name of a pass of the default sequence ({@link PassSequence#nativeOrder()}). A rule after
   * an anchor that a validation checkpoint follows runs before that checkpoint. Rules at one anchor
   * run in registration order.
   */
  record Placement(Side side, String anchor) {

    /** Before or after the anchor. */
    public enum Side {
      BEFORE,
      AFTER
    }

    public Placement {
      Objects.requireNonNull(side, "side");
      Objects.requireNonNull(anchor, "anchor");
    }

    public static Placement before(String anchor) {
      return new Placement(Side.BEFORE, anchor);
    }

    public static Placement after(String anchor) {
      return new Placement(Side.AFTER, anchor);
    }

    /** {@code before <anchor>} or {@code after <anchor>}, as the trace shows it. */
    public String render() {
      return (side == Side.BEFORE ? "before " : "after ") + anchor;
    }
  }
}
