package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.planner.OperatorReads;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinCondition;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The properties of each node scan and extend that only the filters of the chain directly above it
 * read: no other operator reads them, and they leave scope at a projection, aggregate or distinct
 * reached through operators that pass the scan's vectors on without copying them. When the scan
 * owns those filters as its predicates, nothing reads the property after them, so the scan need not
 * decode it at the rows that pass.
 *
 * <p>Pass-through operators are filters, flattens, label filters, extends, semi maskers, limits,
 * multiplicity reducers and hash joins entered from their probe side. Any other operator above the
 * chain while the property is in scope keeps it (it may copy every column in scope), and so does
 * the plan's root.
 */
final class PredicateOnlyProperties {

  /** Per scan, each predicate-only property's unique name with the chain filters that read it. */
  private final Map<LogicalOperator, Map<String, List<LogicalOperator.Filter>>> byScan =
      new IdentityHashMap<>();

  private PredicateOnlyProperties() {}

  static PredicateOnlyProperties of(LogicalOperator root) {
    PredicateOnlyProperties result = new PredicateOnlyProperties();
    result.visit(root, new ArrayList<>());
    return result;
  }

  /**
   * The predicate-only properties of a node scan or extend {@code scan}, by unique name, each with
   * the filters of its chain that read it; empty when it has none.
   */
  Map<String, List<LogicalOperator.Filter>> forScan(LogicalOperator scan) {
    return byScan.getOrDefault(scan, Map.of());
  }

  private void visit(LogicalOperator operator, List<LogicalOperator> ancestors) {
    List<PropertyExpression> properties =
        operator instanceof LogicalOperator.ScanNodeTable scan
            ? scan.properties()
            : operator instanceof LogicalOperator.Extend extend ? extend.properties() : List.of();
    if (!properties.isEmpty()) {
      Map<String, List<LogicalOperator.Filter>> found =
          predicateOnly(operator, properties, ancestors);
      if (!found.isEmpty()) {
        byScan.put(operator, found);
      }
    }
    ancestors.add(operator);
    for (LogicalOperator child : operator.children()) {
      visit(child, ancestors);
    }
    ancestors.removeLast();
  }

  private static Map<String, List<LogicalOperator.Filter>> predicateOnly(
      LogicalOperator scan, List<PropertyExpression> properties, List<LogicalOperator> ancestors) {
    Map<String, PropertyExpression> remaining = new HashMap<>();
    for (PropertyExpression property : properties) {
      remaining.put(property.uniqueName(), property);
    }
    Map<String, List<LogicalOperator.Filter>> readers = new HashMap<>();
    int level = ancestors.size() - 1;
    while (level >= 0 && ancestors.get(level) instanceof LogicalOperator.Filter filter) {
      Set<String> read = new HashSet<>();
      OperatorReads.collect(filter.predicate(), read);
      for (String name : read) {
        if (remaining.containsKey(name)) {
          readers.computeIfAbsent(name, ignored -> new ArrayList<>()).add(filter);
        }
      }
      level--;
    }
    remaining.keySet().retainAll(readers.keySet());
    LogicalOperator child = level + 1 < ancestors.size() ? ancestors.get(level + 1) : scan;
    while (!remaining.isEmpty()) {
      if (level < 0) {
        return Map.of();
      }
      LogicalOperator operator = ancestors.get(level);
      remaining.keySet().removeAll(reads(operator));
      if (operator instanceof LogicalOperator.Projection
          || operator instanceof LogicalOperator.Aggregate
          || operator instanceof LogicalOperator.Distinct) {
        remaining.values().removeIf(property -> operator.schema().inScope(property));
        break;
      }
      if (!passesThrough(operator, child)) {
        return Map.of();
      }
      child = operator;
      level--;
    }
    Map<String, List<LogicalOperator.Filter>> result = new HashMap<>();
    for (String name : remaining.keySet()) {
      result.put(name, List.copyOf(readers.get(name)));
    }
    return result;
  }

  private static Set<String> reads(LogicalOperator operator) {
    Set<String> read = new HashSet<>();
    for (BoundExpression expression : OperatorReads.expressions(operator)) {
      OperatorReads.collect(expression, read);
    }
    if (operator instanceof LogicalOperator.Projection projection) {
      for (BoundExpression expression : projection.expressions()) {
        OperatorReads.collect(expression, read);
      }
    } else if (operator instanceof LogicalOperator.HashJoin join) {
      for (JoinCondition condition : join.conditions()) {
        OperatorReads.collect(condition.probeKey(), read);
        OperatorReads.collect(condition.buildKey(), read);
      }
    }
    return read;
  }

  private static boolean passesThrough(LogicalOperator operator, LogicalOperator child) {
    if (operator instanceof LogicalOperator.HashJoin join) {
      return join.probe() == child;
    }
    return operator instanceof LogicalOperator.Filter
        || operator instanceof LogicalOperator.Flatten
        || operator instanceof LogicalOperator.NodeLabelFilter
        || operator instanceof LogicalOperator.Extend
        || operator instanceof LogicalOperator.SemiMasker
        || operator instanceof LogicalOperator.Limit
        || operator instanceof LogicalOperator.MultiplicityReducer;
  }
}
