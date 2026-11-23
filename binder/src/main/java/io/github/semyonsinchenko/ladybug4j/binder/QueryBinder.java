package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PathExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.SubqueryExpression;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogNames;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.TypeSupport;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.TypeAdmission;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyShape;
import io.github.semyonsinchenko.ladybug4j.parser.UnsupportedSyntax;
import io.github.semyonsinchenko.ladybug4j.parser.query.MatchClause;
import io.github.semyonsinchenko.ladybug4j.parser.query.MatchClauseType;
import io.github.semyonsinchenko.ladybug4j.parser.query.QueryPart;
import io.github.semyonsinchenko.ladybug4j.parser.query.ReadingClause;
import io.github.semyonsinchenko.ladybug4j.parser.query.RegularQuery;
import io.github.semyonsinchenko.ladybug4j.parser.query.SingleQuery;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Port of native {@code bind_query.cpp} plus the {@code BoundStatementRewriter} that native {@code
 * Binder::bind} runs: consecutive {@code MATCH} clauses merge, query-graph labels are pruned by
 * connectivity (without failing on an empty result), and {@code ANY} projections become {@code
 * STRING}. Errors native raises only while planning or mapping are raised last, in that order:
 * invalid {@code SKIP}/{@code LIMIT} values, then aggregates outside the projection. Constructs
 * native accepts but Ladybug4j does not evaluate (pattern-valued or {@code TIMESTAMP}-keyed
 * projections) are rejected after every native error check.
 */
final class QueryBinder {

  private static final String AGGREGATE_EVALUATION =
      "Cannot evaluate expression with type AGGREGATE_FUNCTION.";

  private static final String SKIP_LIMIT_VALUE =
      "Runtime exception: The number of rows to skip/limit must be a non-negative integer.";

  private final BindingState state;
  private final ExpressionBinder expressions;
  private final MatchBinder matches;
  private final ProjectionBinder projections;

  QueryBinder(BindingState state) {
    this.state = state;
    this.expressions = new ExpressionBinder(state);
    this.matches = expressions.matches();
    this.projections = new ProjectionBinder(state, expressions);
  }

  /**
   * Native {@code bindQuery}: binds every single query with a cleared scope. A {@code UNION} of
   * several single queries has no supported semantics yet; it is rejected with the parser's stable
   * syntax code before anything binds, which only a statement built without the parser can reach.
   */
  BoundRegularQuery bind(RegularQuery query, CatalogSnapshot snapshot) {
    if (query.singleQueries().size() > 1) {
      throw UnsupportedSyntax.UNION.at(query.singleQueries().get(1).span());
    }
    List<NormalizedSingleQuery> singleQueries = new ArrayList<>();
    for (SingleQuery single : query.singleQueries()) {
      state.scope.clear();
      singleQueries.add(bindSingleQuery(single));
    }
    return new BoundRegularQuery(
        singleQueries,
        singleQueries.getFirst().statementResult(),
        new BindingDependencies(snapshot.version(), state.registry.version()),
        ParameterSignature.of(state.parameterNames, state.parameters),
        state.valueDependent);
  }

  /** Native {@code saveScope}: an independent copy of the current variable scope. */
  BinderScope saveScope() {
    return state.scope.copy();
  }

  /** Native {@code restoreScope}: the scope holds exactly {@code saved}'s variables again. */
  void restoreScope(BinderScope saved) {
    state.scope.restore(saved);
  }

  /** One bound query part before the bound-statement rewriters run. */
  private record BoundPart(
      List<MatchBinder.Bound> clauses,
      ProjectionBinder.Bound projection,
      Optional<BoundExpression> predicate) {}

  /**
   * Native {@code bindSingleQuery}: each {@code WITH} part binds its reading clauses and then its
   * {@code WITH} clause, and the final part its reading clauses and {@code RETURN}. The rewriters
   * then run in native order: the {@code WITH} projection rewrite, match merging inside each part,
   * label pruning, and default types. Errors native raises only while planning or mapping follow,
   * each over every part in order, then the constructs Ladybug4j does not evaluate.
   */
  private NormalizedSingleQuery bindSingleQuery(SingleQuery single) {
    List<BoundPart> parts = new ArrayList<>();
    for (QueryPart part : single.queryParts()) {
      List<MatchBinder.Bound> clauses = bindReadingClauses(part.readingClauses());
      ProjectionBinder.BoundWith with = projections.bindWithClause(part);
      parts.add(new BoundPart(clauses, with.projection(), with.predicate()));
    }
    List<MatchBinder.Bound> finalClauses = bindReadingClauses(single.readingClauses());
    ProjectionBinder.Bound returned = projections.bindReturnClause(single.returnClause());
    parts.add(new BoundPart(finalClauses, returned, Optional.empty()));

    List<WithProjectionRewriter.Part> rewriterInput = new ArrayList<>();
    for (BoundPart part : parts) {
      List<BoundExpression> readingPredicates = new ArrayList<>();
      for (MatchBinder.Bound clause : part.clauses()) {
        if (clause.predicate != null) {
          readingPredicates.add(clause.predicate);
        }
      }
      rewriterInput.add(
          new WithProjectionRewriter.Part(
              readingPredicates, part.projection().body(), part.predicate()));
    }
    List<BoundProjectionBody> rewritten = WithProjectionRewriter.rewrite(rewriterInput, state);

    List<List<MatchBinder.Bound>> matches = new ArrayList<>();
    for (BoundPart part : parts) {
      List<MatchBinder.Bound> normalized = normalizeMatchClauses(part.clauses());
      for (MatchBinder.Bound match : normalized) {
        // Native MatchClausePatternLabelRewriter skips optional clauses.
        if (match.type != MatchClauseType.OPTIONAL_MATCH) {
          for (QueryGraphState graph : match.collection.graphs) {
            pruneLabels(graph);
          }
        }
      }
      for (MatchBinder.Bound match : normalized) {
        match.predicate = match.predicate == null ? null : republishPatterns(match.predicate);
      }
      matches.add(normalized);
    }
    List<OptionalLong> skips = new ArrayList<>();
    List<OptionalLong> limits = new ArrayList<>();
    for (BoundPart part : parts) {
      // Native maps ORDER BY with LIMIT to a top-k, which checks the limit before the skip; a
      // plain limit checks the skip first.
      ProjectionBinder.Bound projection = part.projection();
      if (!projection.body().orderByExpressions().isEmpty() && projection.limit().isPresent()) {
        OptionalLong limit = rowCount(projection.limit(), "limit");
        skips.add(rowCount(projection.skip(), "skip"));
        limits.add(limit);
      } else {
        skips.add(rowCount(projection.skip(), "skip"));
        limits.add(rowCount(projection.limit(), "limit"));
      }
    }
    for (int i = 0; i < parts.size(); i++) {
      Set<String> carried = new HashSet<>();
      if (i > 0) {
        for (BoundExpression expression : rewritten.get(i - 1).projectionExpressions()) {
          carried.add(expression.uniqueName());
        }
      }
      for (MatchBinder.Bound match : matches.get(i)) {
        requireNoAggregateToEvaluate(match, rewritten.get(i), Optional.empty(), carried);
      }
      requireNoAggregateToEvaluate(null, rewritten.get(i), parts.get(i).predicate(), carried);
    }
    List<BoundProjectionBody> bodies = new ArrayList<>();
    List<Optional<BoundExpression>> predicates = new ArrayList<>();
    for (int i = 0; i < parts.size(); i++) {
      bodies.add(
          solveDefaultTypes(republishPatterns(rewritten.get(i)), skips.get(i), limits.get(i)));
      predicates.add(parts.get(i).predicate().map(this::republishPatterns));
    }
    for (int i = 0; i < parts.size(); i++) {
      if (i < parts.size() - 1) {
        requireCarriable(parts.get(i).projection().body());
      }
      for (MatchBinder.Bound match : matches.get(i)) {
        if (match.predicate != null) {
          requireEvaluableValues(match.predicate, "WHERE predicate");
        }
      }
      if (predicates.get(i).isPresent()) {
        requireEvaluableValues(predicates.get(i).get(), "WITH predicate");
      }
      requireEvaluableProjection(bodies.get(i));
    }

    BoundProjectionBody body = bodies.getLast();
    List<BoundStatementResult.Column> columns = new ArrayList<>();
    for (int i = 0; i < body.projectionExpressions().size(); i++) {
      BoundExpression expression = body.projectionExpressions().get(i);
      columns.add(
          new BoundStatementResult.Column(
              returned.columnNames().get(i), expression.type(), expression.nullable(), expression));
    }
    List<NormalizedQueryPart> normalized = new ArrayList<>();
    for (int i = 0; i < parts.size(); i++) {
      List<BoundReadingClause> readingClauses = new ArrayList<>();
      for (MatchBinder.Bound match : matches.get(i)) {
        readingClauses.add(
            new BoundMatchClause(
                match.collection.snapshot(), Optional.ofNullable(match.predicate), match.type));
      }
      normalized.add(new NormalizedQueryPart(readingClauses, bodies.get(i), predicates.get(i)));
    }
    return new NormalizedSingleQuery(normalized, new BoundStatementResult(columns));
  }

  private List<MatchBinder.Bound> bindReadingClauses(List<ReadingClause> clauses) {
    List<MatchBinder.Bound> bound = new ArrayList<>();
    for (ReadingClause clause : clauses) {
      bound.add(bindReadingClause(clause));
    }
    return bound;
  }

  /**
   * Native fails while mapping an aggregate it cannot read from a computed column: one in a match
   * predicate, one in an order key of a projection without aggregates, and one in a {@code WITH}
   * predicate that is not one of the part's projected aggregates. A projected aggregate shares its
   * unique name with the predicate's, which reads the computed column. {@code carried} holds the
   * unique names of the previous part's projection: native's expression mapper reads an expression
   * in scope as a column, so a carried aggregate, or an expression over one, is never evaluated.
   */
  private static void requireNoAggregateToEvaluate(
      MatchBinder.Bound match,
      BoundProjectionBody body,
      Optional<BoundExpression> predicate,
      Set<String> carried) {
    if (match != null && match.predicate != null) {
      AggregateFunctionExpression aggregate = firstAggregate(match.predicate, carried);
      if (aggregate != null) {
        throw new BinderException(AGGREGATE_EVALUATION, aggregate.span());
      }
    }
    if (!body.hasAggregates()) {
      for (BoundExpression key : body.orderByExpressions()) {
        AggregateFunctionExpression aggregate = firstAggregate(key, carried);
        if (aggregate != null) {
          throw new BinderException(AGGREGATE_EVALUATION, aggregate.span());
        }
      }
    }
    if (predicate.isPresent()) {
      Set<String> projected = new HashSet<>(carried);
      for (BoundExpression aggregate : body.aggregateExpressions()) {
        projected.add(aggregate.uniqueName());
      }
      AggregateFunctionExpression aggregate = firstAggregate(predicate.get(), projected);
      if (aggregate != null) {
        throw new BinderException(AGGREGATE_EVALUATION, aggregate.span());
      }
    }
  }

  /**
   * A recursive relationship, a named path, or an undirected relationship projected by a {@code
   * WITH} that is not the last part. Native carries them; Ladybug4j's path tracking and directed
   * relationship values are not specified across a projection (design D3 of change 115).
   */
  private static void requireCarriable(BoundProjectionBody body) {
    for (BoundExpression expression : body.projectionExpressions()) {
      switch (expression) {
        case PathExpression path ->
            UnsupportedExpressions.reject(
                "named path " + path.variableName() + " carried through WITH");
        case RelExpression rel when rel.isRecursive() ->
            UnsupportedExpressions.reject(
                "recursive relationship " + rel.variableName() + " carried through WITH");
        case RelExpression rel when rel.undirected() ->
            UnsupportedTypes.reject(
                "undirected relationship " + rel.variableName() + " carried through WITH");
        case RelExpression _,
            NodeExpression _,
            PropertyExpression _,
            LiteralExpression _,
            BoundExpression.ParameterExpression _,
            ScalarFunctionExpression _,
            AggregateFunctionExpression _,
            BoundExpression.VariableExpression _,
            BoundExpression.LambdaExpression _,
            BoundExpression.SubqueryExpression _,
            BoundExpression.CaseExpression _ -> {}
      }
    }
  }

  /** Native {@code bindReadingClause}: one case per reading-clause kind. */
  private MatchBinder.Bound bindReadingClause(ReadingClause clause) {
    return switch (clause) {
      case MatchClause match -> matches.bindMatchClause(match);
    };
  }

  /**
   * Native {@code NormalizedQueryPartMatchRewriter}: when every reading clause of the part is a
   * plain {@code MATCH}, one leading clause absorbs the others; a part with an optional clause
   * keeps every clause.
   */
  private List<MatchBinder.Bound> normalizeMatchClauses(List<MatchBinder.Bound> clauses) {
    if (clauses.isEmpty()) {
      return List.of();
    }
    for (MatchBinder.Bound clause : clauses) {
      if (clause.type != MatchClauseType.MATCH) {
        return clauses;
      }
    }
    MatchBinder.Bound leading = clauses.get(0);
    for (int i = 1; i < clauses.size(); i++) {
      MatchBinder.Bound other = clauses.get(i);
      leading.collection.merge(other.collection);
      leading.predicate = expressions.combineAnd(leading.predicate, other.predicate);
    }
    return List.of(leading);
  }

  /**
   * Native {@code QueryGraphLabelAnalyzer::pruneLabel} with {@code throwOnViolate = false}: each
   * node keeps the tables its relationships can connect to, then each relationship keeps the groups
   * that connect its current endpoint tables. Entries may become empty.
   */
  private static void pruneLabels(QueryGraphState graph) {
    for (NodeState node : List.copyOf(graph.nodes)) {
      for (RelState rel : graph.rels) {
        // Native pruneNode skips a recursive relationship: its endpoints are connected
        // transitively through the intermediate node tables, not by a direct endpoint overlap.
        if (rel.recursive != null) {
          continue;
        }
        boolean isSrc = rel.src.uniqueName.equals(node.uniqueName);
        boolean isDst = rel.dst.uniqueName.equals(node.uniqueName);
        Set<Long> candidates = new HashSet<>();
        for (CatalogEntry entry : rel.entries) {
          if (rel.undirected ? isSrc || isDst : isSrc) {
            candidates.addAll(endpointTables(entry, true));
          }
          if (rel.undirected ? isSrc || isDst : !isSrc && isDst) {
            candidates.addAll(endpointTables(entry, false));
          }
        }
        if (candidates.isEmpty()) {
          continue;
        }
        node.entries.removeIf(entry -> !candidates.contains(entry.oid().value()));
      }
    }
    for (RelState rel : graph.rels) {
      // Native pruneRel leaves a recursive relationship's entries untouched, for the same reason.
      if (rel.recursive != null) {
        continue;
      }
      Set<Long> srcTables = tableIds(rel.src.entries);
      Set<Long> dstTables = tableIds(rel.dst.entries);
      rel.entries.removeIf(
          entry -> {
            Set<Long> relSrc = endpointTables(entry, true);
            Set<Long> relDst = endpointTables(entry, false);
            boolean forward = overlaps(srcTables, relSrc) && overlaps(dstTables, relDst);
            boolean backward = overlaps(dstTables, relSrc) && overlaps(srcTables, relDst);
            return !(forward || (rel.undirected && backward));
          });
    }
  }

  private static Set<Long> endpointTables(CatalogEntry relGroup, boolean source) {
    Set<Long> tables = new HashSet<>();
    for (CatalogEntry.RelTableInfo info :
        ((CatalogEntry.RelGroupPayload) relGroup.payload()).relTableInfos()) {
      tables.add(source ? info.srcTableId() : info.dstTableId());
    }
    return tables;
  }

  private static Set<Long> tableIds(List<CatalogEntry> entries) {
    Set<Long> ids = new HashSet<>();
    for (CatalogEntry entry : entries) {
      ids.add(entry.oid().value());
    }
    return ids;
  }

  private static boolean overlaps(Set<Long> left, Set<Long> right) {
    for (Long id : left) {
      if (right.contains(id)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Native shares one mutable pattern object between the query graph and every expression that
   * references it, so variable reuse, the self-loop rewrite, and label pruning are visible
   * everywhere. Ladybug4j publishes immutable snapshots while binding, so every node and
   * relationship reference is replaced by its final state once the patterns stop changing.
   */
  private BoundExpression republishPatterns(BoundExpression expression) {
    return switch (expression) {
      case NodeExpression node ->
          state.nodes.get(node.uniqueName()).snapshot(node.alias(), node.span());
      case RelExpression rel -> state.rels.get(rel.uniqueName()).snapshot(rel.alias(), rel.span());
      // A path's element snapshots are final once the patterns stop changing.
      case BoundExpression.PathExpression path -> path;
      case ScalarFunctionExpression function ->
          new ScalarFunctionExpression(
              function.expressionType(),
              function.overload(),
              republishPatterns(function.children()),
              function.type(),
              function.nullable(),
              function.alias(),
              function.span(),
              function.fixedUniqueName(),
              function.fixedRendering());
      case AggregateFunctionExpression aggregate ->
          new AggregateFunctionExpression(
              aggregate.uniqueName(),
              aggregate.overload(),
              republishPatterns(aggregate.children()),
              aggregate.alias(),
              aggregate.span());
      case BoundExpression.CaseExpression caseExpression ->
          caseExpression.withChildren(republishPatterns(caseExpression.children()));
      case PropertyExpression property -> property;
      case LiteralExpression literal -> literal;
      case BoundExpression.ParameterExpression parameter -> parameter;
      case BoundExpression.VariableExpression variable -> variable;
      case BoundExpression.LambdaExpression lambda ->
          lambda.isBound()
              ? lambda.bound(lambda.variables(), republishPatterns(lambda.body()))
              : lambda;
      case SubqueryExpression subquery ->
          new SubqueryExpression(
              subquery.uniqueName(),
              subquery.rawName(),
              subquery.subqueryType(),
              state.subqueryGraphs.get(subquery.uniqueName()).snapshot(),
              subquery.predicate() == null ? null : republishPatterns(subquery.predicate()),
              subquery.countStar(),
              subquery.projection(),
              subquery.alias(),
              subquery.span());
    };
  }

  private List<BoundExpression> republishPatterns(List<BoundExpression> expressions) {
    List<BoundExpression> result = new ArrayList<>(expressions.size());
    for (BoundExpression expression : expressions) {
      result.add(republishPatterns(expression));
    }
    return result;
  }

  private BoundProjectionBody republishPatterns(BoundProjectionBody body) {
    return new BoundProjectionBody(
        body.distinct(),
        republishPatterns(body.projectionExpressions()),
        republishPatterns(body.groupByExpressions()),
        republishPatterns(body.aggregateExpressions()),
        republishPatterns(body.orderByExpressions()),
        body.ascending(),
        body.skip(),
        body.limit());
  }

  /**
   * Native {@code ExpressionUtil::evaluateAsSkipLimit}: a non-negative integer literal or
   * parameter. An untyped null parameter fails native's {@code canEvaluateAsLiteral} check first.
   */
  private static OptionalLong rowCount(
      Optional<ProjectionBinder.RowCount> rowCount, String skipOrLimit) {
    if (rowCount.isEmpty()) {
      return OptionalLong.empty();
    }
    BoundValue value = rowCount.get().value();
    if (value instanceof BoundValue.NullValue && rowCount.get().parameter() != null) {
      throw new BinderException(
          "Runtime exception: Cannot evaluate "
              + rowCount.get().parameter()
              + " as a valid "
              + skipOrLimit
              + " number.",
          rowCount.get().span());
    }
    if (value instanceof BoundValue.NullValue) {
      // Native reaches an UNREACHABLE_CODE assertion for an untyped NULL row count.
      UnsupportedExpressions.reject("NULL as a SKIP/LIMIT row count");
    }
    if (value instanceof BoundValue.IntegerValue int64 && int64.value() >= 0) {
      return OptionalLong.of(int64.value());
    }
    throw new BinderException(SKIP_LIMIT_VALUE, rowCount.get().span());
  }

  /**
   * The first aggregate in {@code expression} outside every subexpression whose unique name is in
   * {@code computed}, which is read as a column.
   */
  private static AggregateFunctionExpression firstAggregate(
      BoundExpression expression, Set<String> computed) {
    if (computed.contains(expression.uniqueName())) {
      return null;
    }
    if (expression instanceof AggregateFunctionExpression aggregate) {
      return aggregate;
    }
    for (BoundExpression child : expression.children()) {
      AggregateFunctionExpression found = firstAggregate(child, computed);
      if (found != null) {
        return found;
      }
    }
    return null;
  }

  /**
   * Native {@code DefaultTypeSolver}: projected and ordering expressions still typed {@code ANY}
   * (untyped NULL literals and parameters) become {@code STRING}. Native casts the shared object,
   * so every list holding the same expression sees the new type.
   */
  private static BoundProjectionBody solveDefaultTypes(
      BoundProjectionBody body, OptionalLong skip, OptionalLong limit) {
    Set<String> solved = new HashSet<>();
    for (BoundExpression expression : body.projectionExpressions()) {
      if (expression.type().id() == LogicalTypeId.ANY) {
        solved.add(expression.uniqueName());
      }
    }
    for (BoundExpression expression : body.orderByExpressions()) {
      if (expression.type().id() == LogicalTypeId.ANY) {
        solved.add(expression.uniqueName());
      }
    }
    return new BoundProjectionBody(
        body.distinct(),
        solve(body.projectionExpressions(), solved),
        solve(body.groupByExpressions(), solved),
        body.aggregateExpressions(),
        solve(body.orderByExpressions(), solved),
        body.ascending(),
        skip,
        limit);
  }

  private static List<BoundExpression> solve(
      List<BoundExpression> expressions, Set<String> solved) {
    List<BoundExpression> result = new ArrayList<>();
    for (BoundExpression expression : expressions) {
      if (solved.contains(expression.uniqueName())
          && expression instanceof LiteralExpression literal) {
        result.add(literal.withType(LogicalType.STRING));
      } else if (solved.contains(expression.uniqueName())
          && expression instanceof BoundExpression.ParameterExpression parameter
          && parameter.type().id() == LogicalTypeId.ANY) {
        result.add(parameter.withType(LogicalType.STRING));
      } else {
        result.add(expression);
      }
    }
    return result;
  }

  /**
   * Native binds pattern-valued projections; Ladybug4j admits only a complete node or relationship
   * value (design D2). A value whose property storage cannot read, whose combined type is {@code
   * ANY}, or whose tables declare different types fails here, after every native binder check.
   * Orders, groups, and deduplicates over {@code TIMESTAMP} values stay unsupported.
   */
  private static void requireEvaluableProjection(BoundProjectionBody body) {
    for (BoundExpression expression : body.projectionExpressions()) {
      requireEvaluableValues(expression, "projection");
    }
    for (BoundExpression expression : body.orderByExpressions()) {
      requireEvaluableValues(expression, "ordering key");
    }
    List<BoundExpression> keyed = new ArrayList<>(body.orderByExpressions());
    keyed.addAll(body.groupByExpressions());
    if (body.distinct()) {
      keyed.addAll(body.projectionExpressions());
    }
    for (BoundExpression expression : keyed) {
      LogicalTypeId type = expression.type().id();
      boolean nested =
          type == LogicalTypeId.LIST
              || type == LogicalTypeId.ARRAY
              || type == LogicalTypeId.STRUCT
              || type == LogicalTypeId.MAP
              || type == LogicalTypeId.UNION;
      // A node or fixed relationship pattern keys by its internal ID; a path value, or a graph
      // value that is not a pattern variable, has no key (design D3 of change 114).
      boolean graphValue =
          type == LogicalTypeId.NODE
              || type == LogicalTypeId.REL
              || type == LogicalTypeId.RECURSIVE_REL;
      if (nested
          ? !TypeAdmission.isQueryAdmitted(expression.type())
              || KeyShape.ofOrNull(expression.type()) == null
          : type.support() != TypeSupport.QUERY
              || graphValue && !ExpressionBinder.isPattern(expression)) {
        UnsupportedTypes.reject(
            "ordering, grouping, or DISTINCT over " + type + ": " + expression.render());
      }
    }
  }

  /**
   * Every node or relationship value in {@code expression}: a top-level value or the operand of
   * {@code IS NOT NULL}, the only operator that keeps a value after native's internal-ID rewrites.
   * Function arguments reject graph values when they bind. Node and relationship expressions have
   * no children, so each value is checked once per occurrence.
   */
  private static void requireEvaluableValues(BoundExpression expression, String use) {
    if (expression instanceof PathExpression
        || expression instanceof RelExpression rel && rel.isRecursive()) {
      RecursivePath.requireEvaluable(expression, use);
      return;
    }
    if (expression instanceof NodeExpression node) {
      requireEvaluableValue(use, node.variableName(), node.properties(), node.entries());
      return;
    }
    if (expression instanceof RelExpression rel) {
      if (rel.undirected()) {
        UnsupportedTypes.reject(
            "undirected relationship value " + rel.render() + " used as " + use);
      }
      requireEvaluableValue(use, rel.variableName(), rel.properties(), rel.entries());
      return;
    }
    for (BoundExpression child : expression.children()) {
      requireEvaluableValues(child, expression.expressionType() + " operand");
    }
  }

  /**
   * One node or relationship value: every property of the complete value must be readable, typed
   * (not {@code ANY}), and declared identically by every bound table that stores it, because a
   * per-table difference would need a runtime cast inside the value.
   */
  static void requireEvaluableValue(
      String use,
      String variable,
      List<PropertyExpression> properties,
      List<CatalogEntry> entries) {
    String value = variable + " value used as " + use + ": property ";
    for (PropertyExpression property : properties) {
      if (property.isInternalId()) {
        continue;
      }
      LogicalType type = property.type();
      if (type.id() == LogicalTypeId.ANY) {
        UnsupportedTypes.reject(
            value + property.propertyName() + " has the type ANY: its tables share no common type");
      }
      if (type.id() == LogicalTypeId.NODE
          || type.id() == LogicalTypeId.REL
          || type.id() == LogicalTypeId.RECURSIVE_REL) {
        UnsupportedTypes.reject(
            value + property.propertyName() + " has the graph value type " + type);
      }
      if (type.extraTypeInfo() != LogicalType.None.NONE
          ? !TypeAdmission.isQueryAdmitted(type)
          : type.id().support() != TypeSupport.QUERY && type.id().support() != TypeSupport.SCAN) {
        String path = TypeAdmission.firstRejectionPath(type);
        UnsupportedTypes.reject(
            value
                + property.propertyName()
                + " has unreadable type "
                + type
                + (path == null ? "" : " (" + path + ")"));
      }
      for (BoundExpression.PropertyInfo info : property.infos()) {
        if (!info.exists()) {
          continue;
        }
        CatalogEntry entry = entry(entries, info.tableId());
        LogicalType declared = entry == null ? null : declaredType(entry, property.propertyName());
        if (declared != null && !declared.equals(type)) {
          UnsupportedTypes.reject(
              value
                  + property.propertyName()
                  + " combines to "
                  + type
                  + " but table "
                  + entry.name()
                  + " declares "
                  + declared
                  + ", which would need a cast");
        }
      }
    }
  }

  /** The bound entry with {@code tableId}, or {@code null}. */
  private static CatalogEntry entry(List<CatalogEntry> entries, long tableId) {
    for (CatalogEntry entry : entries) {
      if (entry.oid().value() == tableId) {
        return entry;
      }
    }
    return null;
  }

  /** The declared type of {@code name} in {@code entry}, or {@code null}. */
  private static LogicalType declaredType(CatalogEntry entry, String name) {
    for (CatalogEntry.PropertyDefinition definition : entry.payload().properties().definitions()) {
      if (CatalogNames.equal(definition.name(), name)) {
        return definition.type().type();
      }
    }
    return null;
  }
}
