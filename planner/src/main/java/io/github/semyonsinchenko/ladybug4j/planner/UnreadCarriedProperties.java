package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundCallClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundProjectionBody;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundReadingClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundUnwindClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedSingleQuery;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Leaves out of a non-final {@code WITH} the properties of a carried node that nothing after it
 * reads. The binder projects a carried node as its internal ID and every property, so {@code WITH
 * DISTINCT n} scans, deduplicates and carries every column of {@code n}; a property that no later
 * clause, projection, order or predicate reads, as a property or as a field of a node value, is
 * dead. The node's internal ID stays, which also keeps deduplication unchanged: every property is a
 * function of it.
 *
 * <p>A part that aggregates keeps its items. A property stays when its node's internal ID is not an
 * item of the same projection, when the part's own order or predicate reads it, or when a later
 * part has a {@code CALL} clause, a subquery, a path value or a relationship value, whose reads are
 * not traced here.
 */
final class UnreadCarriedProperties {

  private UnreadCarriedProperties() {}

  /** {@code query} with every unread carried property left out; the same object if none. */
  static BoundRegularQuery apply(BoundRegularQuery query) {
    List<NormalizedSingleQuery> singles = new ArrayList<>();
    boolean changed = false;
    for (NormalizedSingleQuery single : query.singleQueries()) {
      NormalizedSingleQuery rewritten = apply(single);
      changed |= rewritten != single;
      singles.add(rewritten);
    }
    if (!changed) {
      return query;
    }
    return new BoundRegularQuery(
        singles,
        query.statementResult(),
        query.dependencies(),
        query.parameterSignature(),
        query.valueDependent(),
        query.unionAll());
  }

  private static NormalizedSingleQuery apply(NormalizedSingleQuery single) {
    List<NormalizedQueryPart> parts = new ArrayList<>(single.queryParts());
    boolean changed = false;
    for (int i = 0; i < parts.size() - 1; i++) {
      NormalizedQueryPart part = parts.get(i);
      BoundProjectionBody body = part.projectionBody();
      if (body.hasAggregates()) {
        continue;
      }
      Reads reads = new Reads();
      for (BoundExpression expression : body.orderByExpressions()) {
        reads.visit(expression);
      }
      part.projectionBodyPredicate().ifPresent(reads::visit);
      for (int later = i + 1; later < parts.size() && !reads.opaque; later++) {
        reads.visit(parts.get(later));
      }
      if (reads.opaque) {
        continue;
      }
      Set<String> carriedIds = new HashSet<>();
      for (BoundExpression item : body.projectionExpressions()) {
        if (item instanceof PropertyExpression property && property.isInternalId()) {
          carriedIds.add(property.variableUniqueName());
        }
      }
      List<BoundExpression> kept = new ArrayList<>();
      for (BoundExpression item : body.projectionExpressions()) {
        boolean dead =
            item instanceof PropertyExpression property
                && !property.isInternalId()
                && carriedIds.contains(property.variableUniqueName())
                && !reads.properties.contains(property.uniqueName());
        if (!dead) {
          kept.add(item);
        }
      }
      if (kept.size() == body.projectionExpressions().size()) {
        continue;
      }
      parts.set(
          i,
          new NormalizedQueryPart(
              part.readingClauses(),
              new BoundProjectionBody(
                  body.distinct(),
                  kept,
                  body.groupByExpressions(),
                  body.aggregateExpressions(),
                  body.orderByExpressions(),
                  body.ascending(),
                  body.skip(),
                  body.limit()),
              part.projectionBodyPredicate()));
      changed = true;
    }
    return changed ? new NormalizedSingleQuery(parts, single.statementResult()) : single;
  }

  /** The property unique names a stretch of the query reads; opaque when it cannot tell. */
  private static final class Reads {
    private final Set<String> properties = new HashSet<>();
    private boolean opaque;

    void visit(NormalizedQueryPart part) {
      for (BoundReadingClause reading : part.readingClauses()) {
        switch (reading) {
          case BoundMatchClause clause -> clause.predicate().ifPresent(this::visit);
          case BoundUnwindClause unwind -> visit(unwind.inExpression());
          case BoundCallClause _ -> opaque = true;
        }
      }
      BoundProjectionBody body = part.projectionBody();
      body.projectionExpressions().forEach(this::visit);
      body.groupByExpressions().forEach(this::visit);
      body.aggregateExpressions().forEach(this::visit);
      body.orderByExpressions().forEach(this::visit);
      part.projectionBodyPredicate().ifPresent(this::visit);
    }

    void visit(BoundExpression expression) {
      if (expression instanceof PropertyExpression property) {
        properties.add(property.uniqueName());
        return;
      }
      if (expression instanceof NodeExpression node) {
        for (PropertyExpression property : node.properties()) {
          properties.add(property.uniqueName());
        }
        return;
      }
      if (expression instanceof RelExpression
          || expression instanceof BoundExpression.PathExpression
          || expression instanceof BoundExpression.SubqueryExpression) {
        opaque = true;
        return;
      }
      for (BoundExpression child : expression.children()) {
        visit(child);
      }
    }
  }
}
