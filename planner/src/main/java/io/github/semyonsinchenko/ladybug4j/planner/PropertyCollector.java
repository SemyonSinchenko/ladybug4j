package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.BoundProjectionBody;
import io.github.semyonsinchenko.ladybug4j.binder.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Port of native {@code PropertyCollector} and {@code Expression::splitOnAND}. Native collects
 * properties into an {@code unordered_set}; Ladybug4j keeps first-use order (match predicates, then
 * projection expressions, then order keys), so scans list their properties deterministically.
 */
final class PropertyCollector {

  /** Collected properties per node or relationship unique name. */
  private final Map<String, List<PropertyExpression>> byVariable = new LinkedHashMap<>();

  private PropertyCollector() {}

  /** Every property the query part reads, grouped by the unique name of its variable. */
  static Map<String, List<PropertyExpression>> collect(NormalizedQueryPart part) {
    PropertyCollector collector = new PropertyCollector();
    for (BoundMatchClause clause : part.readingClauses()) {
      clause.predicate().ifPresent(collector::visit);
    }
    BoundProjectionBody body = part.projectionBody();
    for (BoundExpression expression : body.projectionExpressions()) {
      collector.visit(expression);
    }
    for (BoundExpression expression : body.orderByExpressions()) {
      collector.visit(expression);
    }
    Map<String, List<PropertyExpression>> result = new LinkedHashMap<>();
    collector.byVariable.forEach((name, properties) -> result.put(name, List.copyOf(properties)));
    return result;
  }

  private void visit(BoundExpression expression) {
    if (expression instanceof PropertyExpression property) {
      List<PropertyExpression> properties =
          byVariable.computeIfAbsent(property.variableUniqueName(), ignored -> new ArrayList<>());
      if (!properties.contains(property)) {
        properties.add(property);
      }
      return;
    }
    for (BoundExpression child : expression.children()) {
      visit(child);
    }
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
