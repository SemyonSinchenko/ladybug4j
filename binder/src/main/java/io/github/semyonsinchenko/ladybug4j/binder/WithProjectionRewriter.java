package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundProjectionBody;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Port of native {@code WithClauseProjectionRewriter}, the first bound-statement rewriter. Every
 * non-final part's projected node becomes its internal ID plus the node's properties the statement
 * reads, and every projected relationship becomes its source, destination and own internal IDs plus
 * its read properties, so node and relationship values are assembled only where the final part
 * needs them. Constant items are then dropped from parts that neither order nor aggregate, unless
 * they are all a {@code DISTINCT} part projects.
 *
 * <p>Native collects the properties into an unordered set; Ladybug4j keeps first-seen order, which
 * only orders intermediate columns. Native may list an expanded internal ID or property twice (the
 * node's own and one collected from {@code count(a)}); Ladybug4j adds an expanded expression only
 * when its unique name is not projected yet. Items the user projected are always kept. Recursive
 * relationships and paths are kept as value items.
 */
final class WithProjectionRewriter {

  /** One part's expressions the property collection visits, and its projection to rewrite. */
  record Part(
      List<BoundExpression> readingPredicates,
      BoundProjectionBody body,
      Optional<BoundExpression> predicate) {}

  private final BindingState state;

  /** Read properties by variable unique name, each keyed by its own unique name. */
  private final Map<String, Map<String, PropertyExpression>> propertiesByVariable =
      new LinkedHashMap<>();

  private WithProjectionRewriter(BindingState state) {
    this.state = state;
  }

  /** The bodies of {@code parts} in order, the non-final ones rewritten. */
  static List<BoundProjectionBody> rewrite(List<Part> parts, BindingState state) {
    WithProjectionRewriter rewriter = new WithProjectionRewriter(state);
    rewriter.collectProperties(parts);
    List<BoundProjectionBody> bodies = new ArrayList<>();
    for (int i = 0; i < parts.size(); i++) {
      BoundProjectionBody body = parts.get(i).body();
      bodies.add(i == parts.size() - 1 ? body : rewriter.rewrite(body));
    }
    return bodies;
  }

  /**
   * Native {@code PropertyCollector::visitSingleQuerySkipNodeRel}: every reading-clause predicate
   * and projection-body predicate, the non-final projections and order keys without their top-level
   * node and relationship items, and the final projection and order keys completely, where a node
   * or relationship value reads all its properties.
   */
  private void collectProperties(List<Part> parts) {
    for (int i = 0; i < parts.size(); i++) {
      Part part = parts.get(i);
      boolean last = i == parts.size() - 1;
      for (BoundExpression predicate : part.readingPredicates()) {
        collect(predicate);
      }
      List<BoundExpression> projected = new ArrayList<>(part.body().projectionExpressions());
      projected.addAll(part.body().orderByExpressions());
      for (BoundExpression expression : projected) {
        if (last || !isGraphVariable(expression)) {
          collect(expression);
        }
      }
      part.predicate().ifPresent(this::collect);
    }
  }

  private static boolean isGraphVariable(BoundExpression expression) {
    return expression instanceof NodeExpression || expression instanceof RelExpression;
  }

  /** Native {@code PropertyExprCollector}. */
  private void collect(BoundExpression expression) {
    switch (expression) {
      case PropertyExpression property -> add(property);
      case NodeExpression node -> node.properties().forEach(this::add);
      case RelExpression rel -> rel.properties().forEach(this::add);
      // Native visitSubqueryExpr: the internal ID of every non-empty, non-recursive relationship,
      // then the predicate. A subquery has no expression children natively, so its nodes' internal
      // IDs are not collected.
      case BoundExpression.SubqueryExpression subquery -> {
        for (RelExpression rel : subquery.queryRels()) {
          if (!rel.entries().isEmpty() && !rel.isRecursive()) {
            add(rel.internalId());
          }
        }
        subquery.where().ifPresent(this::collect);
      }
      case BoundExpression.PathExpression _,
          BoundExpression.LiteralExpression _,
          BoundExpression.ParameterExpression _,
          BoundExpression.ScalarFunctionExpression _,
          BoundExpression.AggregateFunctionExpression _,
          BoundExpression.VariableExpression _,
          BoundExpression.LambdaExpression _,
          BoundExpression.CaseExpression _ -> {
        for (BoundExpression child : expression.children()) {
          collect(child);
        }
      }
    }
  }

  /** Collects a read property; an expansion carries no alias, unlike a projected item. */
  private void add(PropertyExpression property) {
    propertiesByVariable
        .computeIfAbsent(property.variableUniqueName(), name -> new LinkedHashMap<>())
        .putIfAbsent(
            property.uniqueName(), property.alias() == null ? property : property.withAlias(null));
  }

  private BoundProjectionBody rewrite(BoundProjectionBody body) {
    List<BoundExpression> projection = rewrite(body.projectionExpressions(), false);
    // A DISTINCT part whose items are all constants keeps them as its keys: without them the
    // distinct would have no key, while it must still return one row over a non-empty input.
    if (!body.hasAggregates()
        && body.orderByExpressions().isEmpty()
        && !(body.distinct() && projection.stream().allMatch(ExpressionBinder::isConstant))) {
      projection.removeIf(ExpressionBinder::isConstant);
    }
    return new BoundProjectionBody(
        body.distinct(),
        projection,
        rewrite(body.groupByExpressions(), true),
        body.aggregateExpressions(),
        body.orderByExpressions(),
        body.ascending(),
        body.skip(),
        body.limit());
  }

  /**
   * The expressions with nodes and relationships expanded. Grouping keys form a set, so {@code
   * keys} also drops a repeated key, such as the internal ID native appends after a node key.
   */
  private List<BoundExpression> rewrite(List<BoundExpression> expressions, boolean keys) {
    List<BoundExpression> result = new ArrayList<>();
    Set<String> names = new HashSet<>();
    for (BoundExpression expression : expressions) {
      switch (expression) {
        case NodeExpression node -> {
          expand(result, names, node.internalId());
          expandProperties(result, names, node.uniqueName());
        }
        case RelExpression rel when !rel.isRecursive() -> {
          expand(result, names, state.nodes.get(rel.srcNodeName()).internalId);
          expand(result, names, state.nodes.get(rel.dstNodeName()).internalId);
          expand(result, names, rel.internalId());
          if (rel.undirected()) {
            expand(result, names, rel.direction());
          }
          expandProperties(result, names, rel.uniqueName());
        }
        // A recursive relationship or path stays a value item, and also carries the properties a
        // later part reads of each recursive relationship in it, such as the _LENGTH that length
        // rewrites to.
        case RelExpression rel -> {
          expand(result, names, rel);
          expandProperties(result, names, rel.uniqueName());
        }
        case BoundExpression.PathExpression path -> {
          expand(result, names, path);
          for (BoundExpression element : path.elements()) {
            if (element instanceof RelExpression rel && rel.isRecursive()) {
              expandProperties(result, names, rel.uniqueName());
            }
          }
        }
        case PropertyExpression _,
            BoundExpression.LiteralExpression _,
            BoundExpression.ParameterExpression _,
            BoundExpression.ScalarFunctionExpression _,
            BoundExpression.AggregateFunctionExpression _,
            BoundExpression.VariableExpression _,
            BoundExpression.LambdaExpression _,
            BoundExpression.SubqueryExpression _,
            BoundExpression.CaseExpression _ -> {
          if (names.add(expression.uniqueName()) || !keys) {
            result.add(expression);
          }
        }
      }
    }
    return result;
  }

  private void expandProperties(
      List<BoundExpression> result, Set<String> names, String variableUniqueName) {
    for (PropertyExpression property :
        propertiesByVariable.getOrDefault(variableUniqueName, Map.of()).values()) {
      expand(result, names, property);
    }
  }

  private static void expand(
      List<BoundExpression> result, Set<String> names, BoundExpression expression) {
    if (names.add(expression.uniqueName())) {
      result.add(expression);
    }
  }
}
