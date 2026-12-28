package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyInfo;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Limit;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.MultiplicityReducer;
import io.github.semyonsinchenko.ladybug4j.planner.plan.Schema;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Native {@code AggKeyDependencyOptimizer}, bottom-up: a key of an aggregate or distinct that the
 * other keys determine becomes a payload, so it is carried instead of hashed and compared.
 *
 * <ul>
 *   <li>A property, node or relationship value of a variable whose internal ID or primary key is a
 *       key is determined by it.
 *   <li>A {@code COLLECT} result is determined by the keys of the aggregate that built it, once per
 *       group: a later key set that determines all of them determines the list.
 * </ul>
 *
 * <p>Divergences from native: a primary key determines its variable only for a property of one
 * table, since two tables may hold the same key value (native {@code isPrimaryKey} accepts the
 * primary key of every bound table). A collect's group keys may be determined by the later keys
 * rather than present among them, which also covers a group key that became a payload of its
 * variable's internal ID. A key moves only when it shares its factorization group with a key that
 * determines it, so the payload is never unflat outside the key group. The distinct whose keys are
 * the result columns keeps them.
 */
final class AggKeyDependencyOptimizer implements OptimizerRule {

  @Override
  public String name() {
    return "AggKeyDependencyOptimizer";
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    // The group keys of every collect seen so far, by the collect's unique name.
    Map<String, List<BoundExpression>> collectKeys = new HashMap<>();
    Distinct resultDistinct = resultDistinct(root);
    return PlanRewrites.transformUp(
        root,
        operator -> {
          if (operator instanceof Aggregate aggregate) {
            Split split = split(aggregate.keys(), aggregate.child().schema(), collectKeys);
            for (AggregateFunctionExpression function : aggregate.aggregates()) {
              if (function.overload().name().equals("COLLECT") && !split.keys.isEmpty()) {
                collectKeys.put(function.uniqueName(), split.keys);
              }
            }
            if (split.payloads.isEmpty()) {
              return aggregate;
            }
            context.reason(
                Describe.operator(aggregate) + ": dependent keys carried " + split.names());
            List<BoundExpression> payloads = new ArrayList<>(aggregate.payloads());
            payloads.addAll(split.payloads);
            return new Aggregate(
                split.keys,
                payloads,
                aggregate.aggregates(),
                aggregate.child(),
                aggregate.alternatives());
          }
          if (operator instanceof Distinct distinct && distinct != resultDistinct) {
            Split split = split(distinct.keys(), distinct.child().schema(), collectKeys);
            if (split.payloads.isEmpty()) {
              return distinct;
            }
            context.reason(
                Describe.operator(distinct) + ": dependent keys carried " + split.names());
            List<BoundExpression> payloads = new ArrayList<>(distinct.payloads());
            payloads.addAll(split.payloads);
            return new Distinct(
                split.keys, payloads, distinct.skip(), distinct.limit(), distinct.child(), null);
          }
          return operator;
        });
  }

  /**
   * The distinct ending an unordered {@code DISTINCT} body below only row-count operators, or null:
   * its keys are the result columns in result order, so it keeps them.
   */
  private static Distinct resultDistinct(LogicalOperator root) {
    LogicalOperator current = root;
    while (current instanceof Limit
        || current instanceof MultiplicityReducer
        || current instanceof Flatten) {
      current = current.children().getFirst();
    }
    return current instanceof Distinct distinct ? distinct : null;
  }

  private record Split(List<BoundExpression> keys, List<BoundExpression> payloads) {
    String names() {
      List<String> names = new ArrayList<>();
      for (BoundExpression payload : payloads) {
        names.add(payload.uniqueName());
      }
      return names.toString();
    }
  }

  private static Split split(
      List<BoundExpression> inputKeys,
      Schema child,
      Map<String, List<BoundExpression>> collectKeys) {
    // The group of each variable's identifying key among the input keys, by variable unique name.
    Map<String, Integer> identified = new HashMap<>();
    for (BoundExpression key : inputKeys) {
      if (key instanceof PropertyExpression property && identifies(property)) {
        identified.putIfAbsent(property.variableUniqueName(), child.groupPos(key));
      }
    }
    // First the values and properties of identified variables, then the collects that the keys
    // left determine; identifying keys always stay keys.
    List<BoundExpression> remaining = new ArrayList<>();
    List<BoundExpression> payloads = new ArrayList<>();
    for (BoundExpression key : inputKeys) {
      boolean dependent =
          !(key instanceof PropertyExpression property && identifies(property))
              && dependsOnVariable(key, child, identified);
      (dependent ? payloads : remaining).add(key);
    }
    Set<String> staying = new HashSet<>();
    for (BoundExpression key : remaining) {
      if (!collectKeys.containsKey(key.uniqueName())) {
        staying.add(key.uniqueName());
      }
    }
    List<BoundExpression> keys = new ArrayList<>();
    for (BoundExpression key : remaining) {
      List<BoundExpression> groupKeys = collectKeys.get(key.uniqueName());
      boolean dependent =
          groupKeys != null
              && determines(groupKeys, child.groupPos(key), child, staying, identified);
      (dependent ? payloads : keys).add(key);
    }
    return new Split(List.copyOf(keys), List.copyOf(payloads));
  }

  /**
   * Whether the staying keys and identified variables determine every one of a collect's {@code
   * groupKeys}, one of them in the collect's {@code group}.
   */
  private static boolean determines(
      List<BoundExpression> groupKeys,
      int group,
      Schema child,
      Set<String> staying,
      Map<String, Integer> identified) {
    boolean sharesGroup = false;
    for (BoundExpression groupKey : groupKeys) {
      Integer pos;
      if (staying.contains(groupKey.uniqueName())) {
        pos = child.groupPos(groupKey);
      } else if (groupKey instanceof PropertyExpression property) {
        pos = identified.get(property.variableUniqueName());
      } else {
        pos = null;
      }
      if (pos == null) {
        return false;
      }
      sharesGroup |= pos == group;
    }
    return sharesGroup;
  }

  /** Whether {@code key} is an internal ID, or the primary key of a single-table variable. */
  private static boolean identifies(PropertyExpression key) {
    if (key.isInternalId()) {
      return true;
    }
    if (key.infos().size() != 1) {
      return false;
    }
    PropertyInfo info = key.infos().getFirst();
    return info.exists() && info.primaryKey();
  }

  /** Whether {@code key} is a value or property of a variable identified in its own group. */
  private static boolean dependsOnVariable(
      BoundExpression key, Schema child, Map<String, Integer> identified) {
    String variable = null;
    if (key instanceof PropertyExpression property) {
      variable = property.variableUniqueName();
    } else if (key instanceof NodeExpression node) {
      variable = node.uniqueName();
    } else if (key instanceof RelExpression rel && !rel.isRecursive()) {
      variable = rel.uniqueName();
    }
    Integer group = variable == null ? null : identified.get(variable);
    return group != null && group == child.groupPos(key);
  }
}
