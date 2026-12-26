package io.github.semyonsinchenko.ladybug4j.main.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundProjectionBody;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundReadingClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.binder.bound.QueryGraph;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryGraph.Edge;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Direct evaluation of a bound statement without a plan: every assignment of nodes and
 * relationships consistent with the query graphs, the whole predicate, then grouping, aggregation,
 * distinct, order, skip, and limit as the bound projection body states them.
 */
final class NaiveMatcher {

  private NaiveMatcher() {}

  /** The result rows in column order. */
  static List<List<Object>> evaluate(BoundStatement statement, InMemoryGraph graph) {
    BoundRegularQuery query = (BoundRegularQuery) statement;
    NormalizedQueryPart part = query.singleQueries().getFirst().queryParts().getFirst();
    List<Map<String, Object>> rows = List.of(new HashMap<>());
    for (BoundReadingClause reading : part.readingClauses()) {
      BoundMatchClause clause =
          switch (reading) {
            case BoundMatchClause match -> match;
            case io.github.semyonsinchenko.ladybug4j.binder.bound.BoundUnwindClause unwind ->
                throw new UnsupportedOperationException("no unwind in the naive matcher");
            case io.github.semyonsinchenko.ladybug4j.binder.bound.BoundCallClause call ->
                throw new UnsupportedOperationException("no CALL in the naive matcher");
          };
      rows = matches(clause, graph);
    }
    return project(part.projectionBody(), rows, statement.statementResult());
  }

  /** Every binding of the clause's graphs that satisfies its predicate. */
  static List<Map<String, Object>> matches(BoundMatchClause clause, InMemoryGraph graph) {
    List<Map<String, Object>> rows = new ArrayList<>(List.of(new HashMap<>()));
    for (QueryGraph queryGraph : clause.collection().graphs()) {
      List<Map<String, Object>> next = new ArrayList<>();
      for (Map<String, Object> row : rows) {
        bindNodes(queryGraph, 0, row, graph, next);
      }
      rows = next;
    }
    List<Map<String, Object>> result = new ArrayList<>();
    for (Map<String, Object> row : rows) {
      if (clause.predicate().isEmpty()
          || RowValues.keeps(RowValues.evaluate(clause.predicate().get(), row))) {
        result.add(row);
      }
    }
    return result;
  }

  private static void bindNodes(
      QueryGraph queryGraph,
      int nodePos,
      Map<String, Object> row,
      InMemoryGraph graph,
      List<Map<String, Object>> out) {
    if (nodePos == queryGraph.nodes().size()) {
      bindRels(queryGraph, 0, row, graph, out);
      return;
    }
    NodeExpression node = queryGraph.nodes().get(nodePos);
    for (CatalogEntry entry : node.entries()) {
      long tableId = entry.oid().value();
      List<Map<String, Object>> tableRows = graph.rows(tableId);
      for (int offset = 0; offset < tableRows.size(); offset++) {
        Map<String, Object> next = new HashMap<>(row);
        next.put(node.internalId().uniqueName(), new InternalId(tableId, offset));
        for (PropertyExpression property : node.properties()) {
          if (!property.isInternalId()) {
            next.put(property.uniqueName(), tableRows.get(offset).get(property.propertyName()));
          }
        }
        bindNodes(queryGraph, nodePos + 1, next, graph, out);
      }
    }
  }

  private static void bindRels(
      QueryGraph queryGraph,
      int relPos,
      Map<String, Object> row,
      InMemoryGraph graph,
      List<Map<String, Object>> out) {
    if (relPos == queryGraph.rels().size()) {
      out.add(row);
      return;
    }
    RelExpression rel = queryGraph.rels().get(relPos);
    Object src = row.get(rel.srcNodeName() + "._ID");
    Object dst = row.get(rel.dstNodeName() + "._ID");
    for (CatalogEntry entry : rel.entries()) {
      for (Edge edge : graph.edges(entry.oid().value())) {
        boolean forward = edge.src().equals(src) && edge.dst().equals(dst);
        boolean backward = rel.undirected() && edge.src().equals(dst) && edge.dst().equals(src);
        if (forward || backward) {
          Map<String, Object> next = new HashMap<>(row);
          next.put(rel.internalId().uniqueName(), edge.id());
          bindRels(queryGraph, relPos + 1, next, graph, out);
        }
      }
    }
  }

  /** The projection body over matched rows, evaluated directly. */
  static List<List<Object>> project(
      BoundProjectionBody body, List<Map<String, Object>> rows, BoundStatementResult result) {
    List<Map<String, Object>> input = rows;
    if (body.hasAggregates()) {
      input = aggregate(body, rows);
    }
    List<Map<String, Object>> projected = new ArrayList<>();
    for (Map<String, Object> row : input) {
      Map<String, Object> out = new LinkedHashMap<>(row);
      for (BoundExpression expression : body.projectionExpressions()) {
        out.put(expression.uniqueName(), RowValues.evaluate(expression, row));
      }
      for (BoundExpression key : body.orderByExpressions()) {
        out.put(key.uniqueName(), RowValues.evaluate(key, out));
      }
      projected.add(out);
    }
    if (body.distinct()) {
      Set<List<Object>> seen = new LinkedHashSet<>();
      List<Map<String, Object>> unique = new ArrayList<>();
      for (Map<String, Object> row : projected) {
        if (seen.add(values(row, body.projectionExpressions()))) {
          unique.add(row);
        }
      }
      projected = unique;
    }
    if (!body.orderByExpressions().isEmpty()) {
      projected = new ArrayList<>(projected);
      projected.sort(LogicalPlanInterpreter.order(body.orderByExpressions(), body.ascending()));
    }
    int from = (int) Math.min(projected.size(), body.skip().orElse(0));
    int to = (int) Math.min(projected.size(), from + body.limit().orElse(Long.MAX_VALUE - from));
    List<List<Object>> out = new ArrayList<>();
    for (Map<String, Object> row : projected.subList(from, to)) {
      List<Object> columns = new ArrayList<>();
      for (BoundStatementResult.Column column : result.columns()) {
        columns.add(row.get(column.expression().uniqueName()));
      }
      out.add(columns);
    }
    return out;
  }

  private static List<Map<String, Object>> aggregate(
      BoundProjectionBody body, List<Map<String, Object>> rows) {
    Map<List<Object>, List<Map<String, Object>>> groups = new LinkedHashMap<>();
    for (Map<String, Object> row : rows) {
      List<Object> key = new ArrayList<>();
      for (BoundExpression expression : body.groupByExpressions()) {
        key.add(RowValues.evaluate(expression, row));
      }
      groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(row);
    }
    if (groups.isEmpty() && body.groupByExpressions().isEmpty()) {
      groups.put(List.of(), List.of());
    }
    List<Map<String, Object>> result = new ArrayList<>();
    for (Map.Entry<List<Object>, List<Map<String, Object>>> group : groups.entrySet()) {
      Map<String, Object> out = new HashMap<>();
      for (int i = 0; i < body.groupByExpressions().size(); i++) {
        out.put(body.groupByExpressions().get(i).uniqueName(), group.getKey().get(i));
      }
      for (BoundExpression expression : body.aggregateExpressions()) {
        AggregateFunctionExpression aggregate = (AggregateFunctionExpression) expression;
        out.put(aggregate.uniqueName(), LogicalPlanInterpreter.count(aggregate, group.getValue()));
      }
      result.add(out);
    }
    return result;
  }

  static List<Object> values(Map<String, Object> row, List<BoundExpression> expressions) {
    List<Object> result = new ArrayList<>();
    for (BoundExpression expression : expressions) {
      result.add(row.get(expression.uniqueName()));
    }
    return result;
  }
}
