package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.planner.plan.Schema;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * Port of {@code flatten_resolver.cpp}: the factorization groups an expression depends on, and the
 * native FlattenAll / FlattenAllButOne rules over them. Native iterates {@code unordered_set}s
 * here; Ladybug4j walks groups in ascending position, so FlattenAllButOne keeps the lowest unflat
 * candidate unflat.
 */
public final class GroupDependencyAnalyzer {

  private GroupDependencyAnalyzer() {}

  /** Native {@code GroupDependencyAnalyzer::getDependentGroups}, ascending. */
  static SortedSet<Integer> dependentGroups(Schema schema, BoundExpression expression) {
    SortedSet<Integer> result = new TreeSet<>();
    visit(schema, expression, result);
    return result;
  }

  static SortedSet<Integer> dependentGroups(
      Schema schema, Collection<? extends BoundExpression> expressions) {
    SortedSet<Integer> result = new TreeSet<>();
    for (BoundExpression expression : expressions) {
      visit(schema, expression, result);
    }
    return result;
  }

  private static void visit(Schema schema, BoundExpression expression, SortedSet<Integer> out) {
    int pos = schema.groupPos(expression);
    if (pos >= 0) {
      out.add(pos);
      return;
    }
    switch (expression) {
      case ScalarFunctionExpression function -> {
        for (BoundExpression child : function.children()) {
          visit(schema, child, out);
        }
      }
      case AggregateFunctionExpression aggregate -> {
        for (BoundExpression child : aggregate.children()) {
          visit(schema, child, out);
        }
      }
      case NodeExpression node -> {
        for (PropertyExpression property : node.properties()) {
          visit(schema, property, out);
        }
        visit(schema, node.internalId(), out);
      }
      case RelExpression rel -> {
        for (PropertyExpression property : rel.properties()) {
          visit(schema, property, out);
        }
        if (rel.undirected() && !rel.isRecursive()) {
          visit(schema, rel.direction(), out);
        }
        visit(schema, rel.internalId(), out);
        visitName(schema, rel.srcNodeName() + "." + PropertyExpression.INTERNAL_ID, out);
        visitName(schema, rel.dstNodeName() + "." + PropertyExpression.INTERNAL_ID, out);
      }
      // A path value reads every segment's value: its node and fixed relationship values, and each
      // recursive relationship's value from its path-property probe.
      case BoundExpression.PathExpression path -> {
        for (BoundExpression element : path.elements()) {
          visit(schema, element, out);
        }
      }
      case PropertyExpression property -> {}
      case LiteralExpression literal -> {}
      case BoundExpression.ParameterExpression parameter -> {}
      // A lambda body reads its variables, which belong to no group, and its captured values. A
      // subquery reads every query node's internal ID and its predicate (native visitSubquery).
      case BoundExpression.LambdaExpression _,
          BoundExpression.SubqueryExpression _,
          BoundExpression.CaseExpression _ -> {
        for (BoundExpression child : expression.children()) {
          visit(schema, child, out);
        }
      }
      case BoundExpression.VariableExpression variable -> {}
    }
  }

  /**
   * Native {@code GroupDependencyAnalyzer} with {@code collectDependentExpr}: the in-scope
   * expressions {@code expression} reads, in visit order, each once. A parameter or literal is a
   * constant of the execution, never a dependency, even when an earlier {@code WITH} projected it
   * into scope (native lists such a projection): a subquery or optional match that reads only
   * constants is not correlated on them, and a conjunct reading one is not pulled up for it.
   */
  public static List<BoundExpression> dependentExpressions(
      Schema schema, BoundExpression expression) {
    List<BoundExpression> result = new ArrayList<>();
    collect(schema, expression, result);
    return result;
  }

  private static void collect(
      Schema schema, BoundExpression expression, List<BoundExpression> out) {
    if (expression instanceof LiteralExpression
        || expression instanceof BoundExpression.ParameterExpression) {
      return;
    }
    if (schema.inScope(expression)) {
      if (!out.contains(expression)) {
        out.add(expression);
      }
      return;
    }
    switch (expression) {
      case NodeExpression node -> {
        for (PropertyExpression property : node.properties()) {
          collect(schema, property, out);
        }
        collect(schema, node.internalId(), out);
      }
      case RelExpression rel -> {
        for (PropertyExpression property : rel.properties()) {
          collect(schema, property, out);
        }
        if (rel.undirected() && !rel.isRecursive()) {
          collect(schema, rel.direction(), out);
        }
        collect(schema, rel.internalId(), out);
        for (BoundExpression inScope : schema.expressionsInScope()) {
          String name = inScope.uniqueName();
          if ((name.equals(rel.srcNodeName() + "." + PropertyExpression.INTERNAL_ID)
                  || name.equals(rel.dstNodeName() + "." + PropertyExpression.INTERNAL_ID))
              && !out.contains(inScope)) {
            out.add(inScope);
          }
        }
      }
      case PropertyExpression _,
          LiteralExpression _,
          BoundExpression.ParameterExpression _,
          BoundExpression.VariableExpression _ -> {}
      case ScalarFunctionExpression _,
          AggregateFunctionExpression _,
          BoundExpression.PathExpression _,
          BoundExpression.LambdaExpression _,
          BoundExpression.SubqueryExpression _,
          BoundExpression.CaseExpression _ -> {
        for (BoundExpression child : expression.children()) {
          collect(schema, child, out);
        }
      }
    }
  }

  private static void visitName(Schema schema, String uniqueName, SortedSet<Integer> out) {
    int pos = schema.groupPos(uniqueName);
    if (pos >= 0) {
      out.add(pos);
    }
  }

  /** The unflat members of {@code groups} in ascending order. */
  private static List<Integer> unflat(Schema schema, SortedSet<Integer> groups) {
    List<Integer> result = new ArrayList<>();
    for (int pos : groups) {
      if (!schema.group(pos).flat()) {
        result.add(pos);
      }
    }
    return result;
  }

  /** Native {@code FlattenAll}: every unflat dependent group. */
  static SortedSet<Integer> flattenAll(Schema schema, SortedSet<Integer> dependentGroups) {
    return new TreeSet<>(unflat(schema, dependentGroups));
  }

  static SortedSet<Integer> flattenAll(
      Schema schema, Collection<? extends BoundExpression> expressions) {
    return flattenAll(schema, dependentGroups(schema, expressions));
  }

  /** Native {@code FlattenAllButOne}: every unflat dependent group except the lowest. */
  static SortedSet<Integer> flattenAllButOne(Schema schema, SortedSet<Integer> dependentGroups) {
    List<Integer> candidates = unflat(schema, dependentGroups);
    return new TreeSet<>(candidates.subList(Math.min(1, candidates.size()), candidates.size()));
  }

  static SortedSet<Integer> flattenAllButOne(Schema schema, BoundExpression expression) {
    return flattenAllButOne(schema, dependentGroups(schema, expression));
  }

  /** The candidate FlattenAllButOne keeps unflat, or {@code -1} when every group is flat. */
  static int keptUnflat(Schema schema, SortedSet<Integer> dependentGroups) {
    List<Integer> candidates = unflat(schema, dependentGroups);
    return candidates.isEmpty() ? -1 : candidates.getFirst();
  }

  /**
   * Native {@code SchemaUtils::getLeadingGroupPos}: the unflat group when there is one, otherwise
   * the last flat group, or {@code -1} for no group.
   */
  static int leadingGroup(Schema schema, SortedSet<Integer> groups) {
    int leading = -1;
    for (int pos : groups) {
      if (!schema.group(pos).flat()) {
        return pos;
      }
      leading = pos;
    }
    return leading;
  }
}
