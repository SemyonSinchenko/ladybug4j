package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression;
import io.github.semyonsinchenko.ladybug4j.parser.query.MatchClause;
import io.github.semyonsinchenko.ladybug4j.parser.query.MatchClauseType;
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
    if (clause.matchClauseType() == MatchClauseType.OPTIONAL_MATCH) {
      requireFixedLengthOptionalPattern(clause, collection);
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
    QueryGraphState.Collection collection = patterns.bindGraphPattern(elements, false);
    BoundExpression predicate = where.map(expressions::bindWhere).orElse(null);
    if (predicate != null) {
      RecursivePath.requireEvaluable(predicate, "WHERE predicate");
    }
    return new Bound(collection, rewriteMatchPattern(collection, predicate), MatchClauseType.MATCH);
  }

  /**
   * Native plans an optional leg with a recursive relationship as a correlated subquery, and an
   * unmatched named path is a non-null empty path; neither is specified here. Checked after the
   * clause binds, so a native error inside it takes precedence.
   */
  private static void requireFixedLengthOptionalPattern(
      MatchClause clause, QueryGraphState.Collection collection) {
    for (PatternElement element : clause.patternElements()) {
      if (element.pathName().isPresent()) {
        UnsupportedPatterns.reject(
            "named path " + element.pathName().get() + " in OPTIONAL MATCH " + element.span());
      }
    }
    for (QueryGraphState graph : collection.graphs) {
      for (RelState rel : graph.rels) {
        if (rel.recursive != null) {
          UnsupportedPatterns.reject(
              "recursive relationship " + rel.variableName + " in OPTIONAL MATCH " + rel.span);
        }
      }
    }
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
    for (QueryGraphState graph : collection.graphs) {
      for (NodeState node : graph.nodes) {
        where = inlineMapPredicates(node.snapshot(), node.propertyData, where);
      }
      for (RelState rel : graph.rels) {
        where = inlineMapPredicates(rel.snapshot(), rel.propertyData, where);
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
