package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundCallClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundProjectionBody;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundReadingClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundUnwindClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedSingleQuery;
import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Port of native {@code PropertyCollector} and {@code Expression::splitOnAND}. Native collects
 * properties into an {@code unordered_set}; Ladybug4j keeps first-use order (match predicates, then
 * projection expressions, then order keys), so scans list their properties deterministically.
 */
final class PropertyCollector {

  /** Collected properties per node or relationship unique name. */
  private final Map<String, List<PropertyExpression>> byVariable = new LinkedHashMap<>();

  /** Unique names of the nodes whose whole value the single query reads. */
  private final Set<String> valueNodes = new LinkedHashSet<>();

  private PropertyCollector() {}

  /**
   * Every property the single query reads, in all of its parts, grouped by the unique name of its
   * variable.
   */
  static Map<String, List<PropertyExpression>> collect(NormalizedSingleQuery single) {
    PropertyCollector collector = new PropertyCollector();
    for (NormalizedQueryPart part : single.queryParts()) {
      collector.visitPart(part);
    }
    Map<String, List<PropertyExpression>> result = new LinkedHashMap<>();
    collector.byVariable.forEach((name, properties) -> result.put(name, List.copyOf(properties)));
    return result;
  }

  /**
   * The unique names of the nodes whose whole value the single query reads; such a node is never
   * planned as trivial. The set also holds the unique name of every recursive relationship whose
   * value is read, directly or through a named path, which its recursive extend tracks.
   */
  static Set<String> valueNodes(NormalizedSingleQuery single) {
    PropertyCollector collector = new PropertyCollector();
    for (NormalizedQueryPart part : single.queryParts()) {
      collector.visitPart(part);
    }
    return Set.copyOf(collector.valueNodes);
  }

  /**
   * {@link #collect} without the reads of {@code keys} as whole projection or order expressions of
   * part {@code partIndex}: after that part's aggregate, such a read is the aggregate's output, not
   * a column of the match below it.
   */
  static Map<String, List<PropertyExpression>> collectOutsideKeys(
      NormalizedSingleQuery single, int partIndex, Set<String> keys) {
    PropertyCollector collector = new PropertyCollector();
    for (int i = 0; i < single.queryParts().size(); i++) {
      NormalizedQueryPart part = single.queryParts().get(i);
      if (i != partIndex) {
        collector.visitPart(part);
        continue;
      }
      for (BoundReadingClause reading : part.readingClauses()) {
        collector.visitReading(reading);
      }
      BoundProjectionBody body = part.projectionBody();
      for (BoundExpression expression : body.projectionExpressions()) {
        if (!keys.contains(expression.uniqueName())) {
          collector.visit(expression);
        }
      }
      for (BoundExpression expression : body.orderByExpressions()) {
        if (!keys.contains(expression.uniqueName())) {
          collector.visit(expression);
        }
      }
      part.projectionBodyPredicate().ifPresent(collector::visit);
    }
    Map<String, List<PropertyExpression>> result = new LinkedHashMap<>();
    collector.byVariable.forEach((name, properties) -> result.put(name, List.copyOf(properties)));
    return result;
  }

  /** The properties {@code subquery} reads inside itself, grouped as {@link #collect} does. */
  static Map<String, List<PropertyExpression>> collect(
      BoundExpression.SubqueryExpression subquery) {
    PropertyCollector collector = new PropertyCollector();
    collector.visit(subquery);
    Map<String, List<PropertyExpression>> result = new LinkedHashMap<>();
    collector.byVariable.forEach((name, properties) -> result.put(name, List.copyOf(properties)));
    return result;
  }

  /** The nodes whose whole value {@code subquery} reads inside itself. */
  static Set<String> valueNodes(BoundExpression.SubqueryExpression subquery) {
    PropertyCollector collector = new PropertyCollector();
    collector.visit(subquery);
    return Set.copyOf(collector.valueNodes);
  }

  private void visitPart(NormalizedQueryPart part) {
    for (BoundReadingClause reading : part.readingClauses()) {
      visitReading(reading);
    }
    BoundProjectionBody body = part.projectionBody();
    for (BoundExpression expression : body.projectionExpressions()) {
      visit(expression);
    }
    for (BoundExpression expression : body.orderByExpressions()) {
      visit(expression);
    }
    part.projectionBodyPredicate().ifPresent(this::visit);
  }

  private void visitReading(BoundReadingClause reading) {
    switch (reading) {
      case BoundMatchClause clause -> clause.predicate().ifPresent(this::visit);
      // Native PropertyCollector::visitUnwind collects the unwound expression.
      case BoundUnwindClause unwind -> visit(unwind.inExpression());
      case BoundCallClause call -> call.predicate().ifPresent(this::visit);
    }
  }

  private void visit(BoundExpression expression) {
    if (expression instanceof PropertyExpression property) {
      add(property);
      return;
    }
    // A whole node or relationship value needs every child of the value: the
    // node's properties, or the relationship's _ID and properties. Its label reads only _ID.
    if (expression instanceof BoundExpression.NodeExpression node) {
      valueNodes.add(node.uniqueName());
      for (PropertyExpression property : node.properties()) {
        add(property);
      }
      return;
    }
    if (expression instanceof BoundExpression.RelExpression rel && !rel.isRecursive()) {
      add(rel.internalId());
      for (PropertyExpression property : rel.properties()) {
        add(property);
      }
      if (rel.undirected()) {
        add(rel.direction());
      }
      return;
    }
    if (expression instanceof BoundExpression.RelExpression rel) {
      valueNodes.add(rel.uniqueName());
      return;
    }
    // Native PropertyExprCollector::visitSubqueryExpr: every non-empty, non-recursive
    // relationship's internal ID, then the predicate; a subquery has no expression children
    // natively, so its nodes' internal IDs are not collected.
    if (expression instanceof BoundExpression.SubqueryExpression subquery) {
      for (BoundExpression.RelExpression rel : subquery.queryRels()) {
        if (!rel.entries().isEmpty() && !rel.isRecursive()) {
          add(rel.internalId());
        }
      }
      subquery.where().ifPresent(this::visit);
      return;
    }
    if (expression instanceof BoundExpression.PathExpression path) {
      PathTracking.collectTracked(path, valueNodes);
    }
    for (BoundExpression child : expression.children()) {
      visit(child);
    }
  }

  /** Adds {@code property} once per unique name: a column is scanned once however it is read. */
  private void add(PropertyExpression property) {
    List<PropertyExpression> properties =
        byVariable.computeIfAbsent(property.variableUniqueName(), ignored -> new ArrayList<>());
    for (PropertyExpression existing : properties) {
      if (existing.uniqueName().equals(property.uniqueName())) {
        return;
      }
    }
    properties.add(property);
  }

  /** Native {@code splitOnAND}: the conjuncts of a predicate in native order. */
  static List<BoundExpression> splitOnAnd(BoundExpression predicate) {
    List<BoundExpression> result = new ArrayList<>();
    split(predicate, result);
    return result;
  }

  private static void split(BoundExpression expression, List<BoundExpression> out) {
    if (expression.expressionType() == ExpressionType.AND) {
      for (BoundExpression child : expression.children()) {
        split(child, out);
      }
    } else {
      out.add(expression);
    }
  }
}
