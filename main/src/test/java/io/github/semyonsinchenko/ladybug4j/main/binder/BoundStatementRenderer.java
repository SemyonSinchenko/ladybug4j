package io.github.semyonsinchenko.ladybug4j.main.binder;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.SubqueryExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundProjectionBody;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundReadingClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.binder.bound.QueryGraph;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import java.util.List;

/**
 * Test-only deterministic text form of a bound statement for the benchmark goldens. Expression
 * unique names spell out their whole tree, so the golden pins the native allocation order of
 * expression IDs, operand order, types, and nullability ({@code ?} marks nullable).
 */
final class BoundStatementRenderer {

  private BoundStatementRenderer() {}

  static String render(BoundStatement statement) {
    StringBuilder out = new StringBuilder();
    BoundRegularQuery query = (BoundRegularQuery) statement;
    out.append("registry ").append(query.dependencies().functionRegistryVersion()).append('\n');
    List<NormalizedQueryPart> parts = query.singleQueries().get(0).queryParts();
    for (int index = 0; index < parts.size(); index++) {
      NormalizedQueryPart part = parts.get(index);
      for (BoundReadingClause reading : part.readingClauses()) {
        if (reading
            instanceof io.github.semyonsinchenko.ladybug4j.binder.bound.BoundUnwindClause unwind) {
          out.append("UNWIND ")
              .append(unwind.inExpression().render())
              .append(" AS ")
              .append(unwind.outExpression().uniqueName())
              .append('\n');
          continue;
        }
        if (reading
            instanceof io.github.semyonsinchenko.ladybug4j.binder.bound.BoundCallClause call) {
          out.append("CALL ").append(call.functionName());
          for (var column : call.columns()) {
            out.append(' ').append(column.uniqueName()).append(" : ").append(column.type());
          }
          out.append(" rows=").append(call.rows().size()).append('\n');
          call.predicate().ifPresent(p -> out.append("  where ").append(p.render()).append('\n'));
          continue;
        }
        BoundMatchClause match = (BoundMatchClause) reading;
        out.append(match.matchClauseType()).append('\n');
        List<QueryGraph> graphs = match.collection().graphs();
        for (int i = 0; i < graphs.size(); i++) {
          out.append("  graph ").append(i).append('\n');
          for (NodeExpression node : graphs.get(i).nodes()) {
            out.append("    node ")
                .append(node.uniqueName())
                .append(" tables=")
                .append(tables(node.entries()))
                .append('\n');
          }
          for (RelExpression rel : graphs.get(i).rels()) {
            out.append("    rel ")
                .append(rel.uniqueName())
                .append(" tables=")
                .append(tables(rel.entries()))
                .append(" src=")
                .append(rel.srcNodeName())
                .append(" dst=")
                .append(rel.dstNodeName());
            if (rel.undirected()) {
              out.append(" undirected direction=").append(rel.directionVariableName());
            }
            out.append('\n');
          }
        }
        match.predicate().ifPresent(p -> out.append("  where ").append(expression(p)).append('\n'));
      }
      projection(part.projectionBody(), index == parts.size() - 1 ? "RETURN" : "WITH", out);
      part.projectionBodyPredicate()
          .ifPresent(
              predicate -> out.append("  where ").append(expression(predicate)).append('\n'));
    }
    for (BoundStatementResult.Column column : query.statementResult().columns()) {
      out.append("column ")
          .append(column.name())
          .append(" : ")
          .append(column.type())
          .append(column.nullable() ? "?" : "")
          .append('\n');
    }
    return out.toString();
  }

  private static void projection(BoundProjectionBody body, String clause, StringBuilder out) {
    out.append(clause).append(body.distinct() ? " DISTINCT" : "").append('\n');
    for (BoundExpression expression : body.projectionExpressions()) {
      out.append("  item ").append(expression(expression)).append('\n');
    }
    for (BoundExpression expression : body.groupByExpressions()) {
      out.append("  group ").append(expression(expression)).append('\n');
    }
    for (BoundExpression expression : body.aggregateExpressions()) {
      out.append("  aggregate ").append(expression(expression)).append('\n');
    }
    for (int i = 0; i < body.orderByExpressions().size(); i++) {
      out.append("  order ")
          .append(expression(body.orderByExpressions().get(i)))
          .append(body.ascending().get(i) ? " ASC" : " DESC")
          .append('\n');
    }
    body.skip().ifPresent(skip -> out.append("  skip ").append(skip).append('\n'));
    body.limit().ifPresent(limit -> out.append("  limit ").append(limit).append('\n'));
  }

  private static String expression(BoundExpression expression) {
    StringBuilder out =
        new StringBuilder(
            expression.uniqueName()
                + " : "
                + expression.type()
                + (expression.nullable() ? "?" : "")
                + (expression.alias() == null ? "" : " as " + expression.alias()));
    subqueries(expression, out);
    return out.toString();
  }

  /** Every subquery inside {@code expression}: its graph, predicate, and projection. */
  private static void subqueries(BoundExpression expression, StringBuilder out) {
    if (expression instanceof SubqueryExpression subquery) {
      out.append(" {").append(subquery.subqueryType());
      for (QueryGraph graph : subquery.collection().graphs()) {
        out.append(" graph[");
        for (NodeExpression node : graph.nodes()) {
          out.append(" node ").append(node.uniqueName()).append(tables(node.entries()));
        }
        for (RelExpression rel : graph.rels()) {
          out.append(" rel ")
              .append(rel.uniqueName())
              .append(tables(rel.entries()))
              .append(' ')
              .append(rel.srcNodeName())
              .append("->")
              .append(rel.dstNodeName());
        }
        out.append(" ]");
      }
      subquery.where().ifPresent(where -> out.append(" where ").append(expression(where)));
      out.append(" count ").append(subquery.countStar().uniqueName());
      out.append(" projection ").append(subquery.projection().renderInternal());
      out.append('}');
      return;
    }
    for (BoundExpression child : expression.children()) {
      subqueries(child, out);
    }
  }

  private static String tables(List<CatalogEntry> entries) {
    return entries.stream().map(CatalogEntry::name).toList().toString();
  }
}
