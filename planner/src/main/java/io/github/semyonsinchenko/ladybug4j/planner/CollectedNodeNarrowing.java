package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundCallClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.SubqueryExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundProjectionBody;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundReadingClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundUnwindClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedSingleQuery;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Narrows a node value that is only collected to the fields the rest of the query reads. {@code
 * collect(n)} packs every property of {@code n} into each element, so the plan scans and carries
 * every property; when the list is read only by {@code UNWIND} into a node whose whole value is not
 * read, by {@code PROPERTIES(list, '_ID')} (the binder's form of {@code x IN list}), or carried
 * unchanged by a later {@code WITH}, every other field is dead. The rewrite gives the collected
 * node only the properties an unwound node reads; its value keeps its type, and the fields it no
 * longer carries are null, which nothing reads.
 *
 * <p>A candidate is a {@code COLLECT} aggregate of a projection body, not in the last part, whose
 * only argument is a node {@code n} that no expression of the query reads other than through that
 * aggregate or as an item of a non-final {@code WITH} that carries it. Every later occurrence of
 * the aggregate must be one of the reads above, and every expression enclosing such an occurrence a
 * scalar function; a query with a {@code CALL} clause or a subquery after the aggregate keeps every
 * field.
 */
final class CollectedNodeNarrowing {

  private CollectedNodeNarrowing() {}

  /** {@code query} with every qualifying collected node narrowed; the same object if none. */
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
    NormalizedSingleQuery current = single;
    List<NormalizedQueryPart> parts = single.queryParts();
    for (int i = 0; i < parts.size() - 1; i++) {
      for (BoundExpression expression : parts.get(i).projectionBody().aggregateExpressions()) {
        if (expression instanceof AggregateFunctionExpression aggregate
            && aggregate.overload().name().equals("COLLECT")
            && aggregate.children().size() == 1
            && aggregate.children().getFirst() instanceof NodeExpression node) {
          NodeExpression narrowed = narrowed(current, i, aggregate, node);
          if (narrowed != null) {
            current = replace(current, aggregate.uniqueName(), narrowed);
          }
        }
      }
    }
    return current;
  }

  /** {@code node} with the properties the query reads through {@code aggregate}, or null. */
  private static NodeExpression narrowed(
      NormalizedSingleQuery single,
      int partIndex,
      AggregateFunctionExpression aggregate,
      NodeExpression node) {
    Reads reads = new Reads(aggregate.uniqueName(), node.uniqueName());
    List<NormalizedQueryPart> parts = single.queryParts();
    for (int i = 0; i < parts.size(); i++) {
      NormalizedQueryPart part = parts.get(i);
      boolean later = i > partIndex;
      for (BoundReadingClause reading : part.readingClauses()) {
        switch (reading) {
          case BoundMatchClause clause -> clause.predicate().ifPresent(e -> reads.visit(e, later));
          case BoundUnwindClause unwind -> {
            if (later
                && unwind.inExpression().uniqueName().equals(aggregate.uniqueName())
                && unwind.node().isPresent()) {
              reads.unwound.add(unwind.node().get());
            } else {
              reads.visit(unwind.inExpression(), later);
            }
          }
          case BoundCallClause _ -> {
            if (later) {
              return null;
            }
          }
        }
      }
      BoundProjectionBody body = part.projectionBody();
      for (BoundExpression expression : body.projectionExpressions()) {
        // A later non-final WITH may carry the list unchanged.
        if (later
            && i < parts.size() - 1
            && expression.uniqueName().equals(aggregate.uniqueName())) {
          continue;
        }
        if (i == partIndex && expression.uniqueName().equals(aggregate.uniqueName())) {
          continue;
        }
        // A non-final WITH may carry the node itself; only its later reads need its fields.
        if (i < parts.size() - 1
            && expression instanceof NodeExpression carried
            && carried.uniqueName().equals(node.uniqueName())) {
          continue;
        }
        reads.visit(expression, later);
      }
      for (BoundExpression expression : body.orderByExpressions()) {
        reads.visit(expression, later);
      }
      part.projectionBodyPredicate().ifPresent(e -> reads.visit(e, later));
    }
    if (reads.rejected) {
      return null;
    }
    Set<String> valueNodes = PropertyCollector.valueNodes(single);
    Map<String, List<PropertyExpression>> collected = PropertyCollector.collect(single);
    Set<String> names = new HashSet<>();
    for (NodeExpression unwound : reads.unwound) {
      if (valueNodes.contains(unwound.uniqueName())) {
        return null;
      }
      for (PropertyExpression property : collected.getOrDefault(unwound.uniqueName(), List.of())) {
        names.add(property.propertyName());
      }
    }
    List<PropertyExpression> kept = new ArrayList<>();
    for (PropertyExpression property : node.properties()) {
      if (names.contains(property.propertyName())) {
        kept.add(property);
      }
    }
    if (kept.size() == node.properties().size()) {
      return null;
    }
    return new NodeExpression(
        node.uniqueName(),
        node.variableName(),
        node.entries(),
        kept,
        node.internalId(),
        node.nodeType(),
        node.label(),
        node.alias(),
        node.span(),
        node.optional());
  }

  /**
   * The occurrences of one collected list and its node: a read of the node outside the aggregate,
   * or a read of the list other than an allowed one, rejects the narrowing.
   */
  private static final class Reads {
    private final String aggregate;
    private final String node;
    private final List<NodeExpression> unwound = new ArrayList<>();
    private boolean rejected;

    Reads(String aggregate, String node) {
      this.aggregate = aggregate;
      this.node = node;
    }

    void visit(BoundExpression expression, boolean later) {
      if (expression.uniqueName().equals(aggregate)) {
        // The list itself: only an allowed parent may read it, which visitChildren checked.
        rejected = true;
        return;
      }
      if (expression instanceof NodeExpression value && value.uniqueName().equals(node)) {
        rejected = true;
        return;
      }
      if (expression instanceof SubqueryExpression && later) {
        rejected = true;
        return;
      }
      if (expression instanceof ScalarFunctionExpression function && isIdProperties(function)) {
        if (function.children().getFirst().uniqueName().equals(aggregate)) {
          return;
        }
      }
      for (BoundExpression child : expression.children()) {
        if (child.uniqueName().equals(aggregate) || containsAggregate(child)) {
          if (!(expression instanceof ScalarFunctionExpression)) {
            rejected = true;
            return;
          }
        }
        visit(child, later);
      }
    }

    private boolean containsAggregate(BoundExpression expression) {
      if (expression.uniqueName().equals(aggregate)) {
        return true;
      }
      for (BoundExpression child : expression.children()) {
        if (containsAggregate(child)) {
          return true;
        }
      }
      return false;
    }
  }

  /** {@code PROPERTIES(list, '_ID')}: the only node field of type {@code INTERNAL_ID} is _ID. */
  private static boolean isIdProperties(ScalarFunctionExpression function) {
    return function.overload().name().equals("PROPERTIES")
        && function.children().size() == 2
        && function.type().extraTypeInfo() instanceof LogicalType.ListTypeInfo list
        && list.child().id() == LogicalTypeId.INTERNAL_ID;
  }

  // Replacement of every occurrence of the aggregate by the aggregate over the narrowed node.

  private static NormalizedSingleQuery replace(
      NormalizedSingleQuery single, String aggregate, NodeExpression narrowed) {
    List<NormalizedQueryPart> parts = new ArrayList<>();
    for (NormalizedQueryPart part : single.queryParts()) {
      List<BoundReadingClause> readings = new ArrayList<>();
      for (BoundReadingClause reading : part.readingClauses()) {
        readings.add(
            switch (reading) {
              case BoundMatchClause clause ->
                  new BoundMatchClause(
                      clause.collection(),
                      clause.predicate().map(e -> replace(e, aggregate, narrowed)),
                      clause.matchClauseType(),
                      clause.timeRespecting());
              case BoundUnwindClause unwind ->
                  new BoundUnwindClause(
                      replace(unwind.inExpression(), aggregate, narrowed),
                      unwind.outExpression(),
                      unwind.node(),
                      unwind.fields());
              case BoundCallClause call -> call;
            });
      }
      BoundProjectionBody body = part.projectionBody();
      BoundProjectionBody rewritten =
          new BoundProjectionBody(
              body.distinct(),
              replaceAll(body.projectionExpressions(), aggregate, narrowed),
              replaceAll(body.groupByExpressions(), aggregate, narrowed),
              replaceAll(body.aggregateExpressions(), aggregate, narrowed),
              replaceAll(body.orderByExpressions(), aggregate, narrowed),
              body.ascending(),
              body.skip(),
              body.limit());
      Optional<BoundExpression> predicate =
          part.projectionBodyPredicate().map(e -> replace(e, aggregate, narrowed));
      parts.add(new NormalizedQueryPart(readings, rewritten, predicate));
    }
    return new NormalizedSingleQuery(parts, single.statementResult());
  }

  private static List<BoundExpression> replaceAll(
      List<BoundExpression> expressions, String aggregate, NodeExpression narrowed) {
    List<BoundExpression> result = new ArrayList<>(expressions.size());
    for (BoundExpression expression : expressions) {
      result.add(replace(expression, aggregate, narrowed));
    }
    return result;
  }

  private static BoundExpression replace(
      BoundExpression expression, String aggregate, NodeExpression narrowed) {
    if (expression instanceof NodeExpression node
        && node.uniqueName().equals(narrowed.uniqueName())) {
      return narrowed;
    }
    if (expression instanceof AggregateFunctionExpression collect
        && collect.uniqueName().equals(aggregate)) {
      return new AggregateFunctionExpression(
          collect.uniqueName(),
          collect.overload(),
          List.of(narrowed),
          collect.alias(),
          collect.span());
    }
    if (!(expression instanceof ScalarFunctionExpression function)) {
      return expression;
    }
    List<BoundExpression> children = new ArrayList<>(function.children().size());
    boolean changed = false;
    for (BoundExpression child : function.children()) {
      BoundExpression replaced = replace(child, aggregate, narrowed);
      changed |= replaced != child;
      children.add(replaced);
    }
    if (!changed) {
      return expression;
    }
    return new ScalarFunctionExpression(
        function.expressionType(),
        function.overload(),
        children,
        function.type(),
        function.nullable(),
        function.alias(),
        function.span(),
        function.fixedUniqueName(),
        function.fixedRendering());
  }
}
