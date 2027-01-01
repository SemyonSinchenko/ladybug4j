package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression;
import io.github.semyonsinchenko.ladybug4j.parser.model.MatchClauseType;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.parser.query.MatchClause;
import io.github.semyonsinchenko.ladybug4j.parser.query.PatternElement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Port of native {@code bind_match.cpp} at {@code v0.22.1}: the graph pattern, the {@code WHERE}
 * predicate cast to {@code BOOL}, and {@code rewriteMatchPattern}, which rewrites self-loops with a
 * fresh destination node plus an internal-ID equality and turns inline property maps into {@code
 * EQUALS} predicates. Each new predicate becomes the left side of an {@code AND} with the predicate
 * built so far, self-loops first, then maps in graph order (nodes, then rels).
 */
final class MatchBinder {

  private final ExpressionBinder expressions;
  private final GraphPatternBinder patterns;

  MatchBinder(ExpressionBinder expressions, GraphPatternBinder patterns) {
    this.expressions = expressions;
    this.patterns = patterns;
  }

  /** One bound {@code MATCH} clause before the statement-level rewriters run. */
  static final class Bound {
    final QueryGraphState.Collection collection;
    BoundExpression predicate;
    final MatchClauseType type;

    Bound(QueryGraphState.Collection collection, BoundExpression predicate, MatchClauseType type) {
      this.collection = collection;
      this.predicate = predicate;
      this.type = type;
    }
  }

  Bound bindMatchClause(MatchClause clause) {
    QueryGraphState.Collection collection =
        patterns.bindGraphPattern(
            clause.patternElements(), clause.matchClauseType() == MatchClauseType.OPTIONAL_MATCH);
    BoundExpression where =
        clause
            .where()
            .map(parsed -> bindClauseWhere(parsed, clause.matchClauseType()))
            .orElse(null);
    if (where != null) {
      RecursivePath.requireEvaluable(where, "WHERE predicate");
    }
    return new Bound(collection, rewriteMatchPattern(collection, where), clause.matchClauseType());
  }

  /**
   * An optional clause's predicate cannot hold a subquery: its correlated leg would need its own
   * analysis.
   */
  private BoundExpression bindClauseWhere(ParsedExpression parsed, MatchClauseType type) {
    if (type == MatchClauseType.OPTIONAL_MATCH) {
      return expressions.bindWhereExcludingSubqueries(parsed, "an OPTIONAL MATCH WHERE");
    }
    return expressions.bindWhere(parsed);
  }

  /**
   * The pattern and {@code WHERE} of a subquery, as native {@code bindSubqueryExpression} binds
   * them: the graph pattern, the predicate cast to {@code BOOL}, then {@code rewriteMatchPattern}.
   * New variables enter the caller's scope, which the caller restores.
   */
  Bound bindSubqueryPattern(List<PatternElement> elements, Optional<ParsedExpression> where) {
    // The subquery applies an enclosing clause's map of a variable it names, as native does, but
    // the enclosing clause, whose own rewrite runs after its WHERE is bound, must still apply it.
    List<GraphPatternBinder.SavedInlineMap> enclosing = patterns.saveInlineMaps();
    try {
      QueryGraphState.Collection collection = patterns.bindGraphPattern(elements, false);
      BoundExpression predicate = where.map(expressions::bindWhere).orElse(null);
      if (predicate != null) {
        RecursivePath.requireEvaluable(predicate, "WHERE predicate");
      }
      return new Bound(
          collection, rewriteMatchPattern(collection, predicate), MatchClauseType.MATCH);
    } finally {
      GraphPatternBinder.restoreInlineMaps(enclosing);
    }
  }

  /** Native {@code createQueryNode(name, entries)}: a node outside any pattern or scope. */
  NodeState replacementNode(String variableName, List<CatalogEntry> entries, SourceSpan span) {
    return patterns.createQueryNode(variableName, entries, false, span, false);
  }

  private BoundExpression rewriteMatchPattern(
      QueryGraphState.Collection collection, BoundExpression where) {
    List<BoundExpression> selfLoopPredicates = new ArrayList<>();
    for (QueryGraphState graph : collection.graphs) {
      for (RelState rel : List.copyOf(graph.rels)) {
        if (!rel.isSelfLoop()) {
          continue;
        }
        NodeState newDst =
            patterns.createQueryNode(
                rel.dst.variableName, rel.dst.entries, false, rel.span, rel.optional);
        graph.addNode(newDst);
        rel.dst = newDst;
        selfLoopPredicates.add(
            expressions.equality(rel.src.internalId, newDst.internalId.at(rel.span), rel.span));
      }
    }
    for (BoundExpression predicate : selfLoopPredicates) {
      where = expressions.combineAnd(predicate, where);
    }
    // An inline map belongs to the clause that wrote it: a later clause reusing the variable,
    // possibly after a WITH that dropped the map's operands, does not apply it again (native does).
    for (QueryGraphState graph : collection.graphs) {
      for (NodeState node : graph.nodes) {
        where = inlineMapPredicates(node.snapshot(), node.propertyData, where);
        node.propertyData.clear();
      }
      for (RelState rel : graph.rels) {
        where = inlineMapPredicates(rel.snapshot(), rel.propertyData, where);
        rel.propertyData.clear();
      }
    }
    return where;
  }

  private BoundExpression inlineMapPredicates(
      BoundExpression pattern,
      Map<String, NodeState.PropertyData> propertyData,
      BoundExpression where) {
    if (propertyData.size() > 1) {
      // Native iterates an unordered case-insensitive map here, so the predicate order of several
      // inline properties on one pattern depends on libstdc++ bucket order.
      UnsupportedPatterns.reject(
          "several inline properties on pattern "
              + pattern.render()
              + ": "
              + propertyData.keySet());
    }
    for (NodeState.PropertyData data : propertyData.values()) {
      BoundExpression property =
          expressions.nodeOrRelProperty(pattern, data.propertyName(), data.patternSpan());
      BoundExpression predicate = expressions.equality(property, data.value(), data.patternSpan());
      where = expressions.combineAnd(predicate, where);
    }
    return where;
  }
}
