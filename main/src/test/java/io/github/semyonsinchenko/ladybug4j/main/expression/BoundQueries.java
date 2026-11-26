package io.github.semyonsinchenko.ladybug4j.main.expression;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.BoundProjectionBody;
import io.github.semyonsinchenko.ladybug4j.binder.BoundReadingClause;
import io.github.semyonsinchenko.ladybug4j.binder.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestSchemas;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Binds queries against the benchmark catalog and collects their scalar expressions. */
final class BoundQueries {

  /** The scalar expressions of one bound query, by role. */
  record Expressions(
      List<BoundExpression> filters,
      List<BoundExpression> projections,
      List<BoundExpression> aggregateInputs,
      List<AggregateFunctionExpression> aggregates) {

    List<BoundExpression> all() {
      List<BoundExpression> out = new ArrayList<>(filters);
      out.addAll(projections);
      out.addAll(aggregateInputs);
      return out;
    }
  }

  private BoundQueries() {}

  static BoundRegularQuery bind(String query) {
    return (BoundRegularQuery)
        Binder.bind(
            BinderFixtures.parse(query),
            TestSchemas.benchmark(),
            FunctionRegistry.builtIn(),
            TestConstants.evaluator());
  }

  /**
   * Every filter predicate, projection and grouping expression, and aggregate input of the query;
   * an aggregate in a projection contributes its children, not itself.
   */
  static Expressions expressions(BoundRegularQuery query) {
    List<BoundExpression> filters = new ArrayList<>();
    List<BoundExpression> projections = new ArrayList<>();
    List<BoundExpression> inputs = new ArrayList<>();
    List<AggregateFunctionExpression> aggregates = new ArrayList<>();
    if (query.singleQueries().size() != 1) {
      throw new IllegalArgumentException(
          "expected one single query, got " + query.singleQueries().size());
    }
    for (NormalizedQueryPart part : query.singleQueries().get(0).queryParts()) {
      for (BoundReadingClause reading : part.readingClauses()) {
        BoundMatchClause match =
            switch (reading) {
              case BoundMatchClause clause -> clause;
            };
        match.predicate().ifPresent(filters::add);
      }
      BoundProjectionBody body = part.projectionBody();
      for (BoundExpression expression : body.projectionExpressions()) {
        if (!(expression instanceof AggregateFunctionExpression)) {
          projections.add(expression);
        }
      }
      projections.addAll(body.groupByExpressions());
      for (BoundExpression aggregate : body.aggregateExpressions()) {
        aggregates.add((AggregateFunctionExpression) aggregate);
        inputs.addAll(aggregate.children());
      }
    }
    return new Expressions(filters, projections, inputs, aggregates);
  }

  /**
   * The leaves an evaluator reads from its input chunks, by unique name: every property, node, and
   * rel reachable from {@code expression}, and every aggregate, which a sink computes into the
   * schema before a later clause reads it.
   */
  static Map<String, BoundExpression> leaves(BoundExpression expression) {
    Map<String, BoundExpression> out = new LinkedHashMap<>();
    collect(expression, out);
    return out;
  }

  private static void collect(BoundExpression expression, Map<String, BoundExpression> out) {
    switch (expression) {
      case PropertyExpression property -> out.putIfAbsent(property.uniqueName(), property);
      case NodeExpression node -> out.putIfAbsent(node.uniqueName(), node);
      case RelExpression rel -> out.putIfAbsent(rel.uniqueName(), rel);
      case AggregateFunctionExpression aggregate ->
          out.putIfAbsent(aggregate.uniqueName(), aggregate);
      default -> {
        for (BoundExpression child : expression.children()) {
          collect(child, out);
        }
      }
    }
  }
}
