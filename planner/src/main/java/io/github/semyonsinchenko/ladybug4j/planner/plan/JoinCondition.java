package io.github.semyonsinchenko.ladybug4j.planner.plan;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import java.util.Objects;

/**
 * One native hash-join condition: the probe-side key equals the build-side key. A node-ID condition
 * names the same internal ID on both sides; a value condition comes from an optional leg correlated
 * through a non-ID expression.
 */
public record JoinCondition(BoundExpression probeKey, BoundExpression buildKey) {

  public JoinCondition {
    Objects.requireNonNull(probeKey, "probeKey");
    Objects.requireNonNull(buildKey, "buildKey");
  }

  /** Native {@code ExpressionUtil::toString} of a pair: {@code probe=build}. */
  String render() {
    return probeKey.render() + "=" + buildKey.render();
  }

  /** Whether both sides are the same node internal ID. */
  public boolean isNodeId() {
    return probeKey instanceof BoundExpression.PropertyExpression property
        && property.isInternalId()
        && probeKey.uniqueName().equals(buildKey.uniqueName());
  }
}
