package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PathExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.ScalarFunctionExpression;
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

  private static final String SKIP_LIMIT_VALUE =
      "Runtime exception: The number of rows to skip/limit must be a non-negative integer.";

  private final BindingState state;
  private final ExpressionBinder expressions;
  private final MatchBinder matches;
  private final ProjectionBinder projections;

  QueryBinder(BindingState state) {
    this.state = state;
    this.expressions = new ExpressionBinder(state);
    GraphPatternBinder patterns = new GraphPatternBinder(state, expressions);
    this.matches = new MatchBinder(expressions, patterns);
    this.projections = new ProjectionBinder(state, expressions);
  }

  /**
   * Native {@code bindQuery}: binds every single query with a cleared scope. A {@code UNION} of
   * several single queries and a {@code WITH} query part have no supported semantics yet; they are
   * rejected with the parser's stable syntax codes before anything binds, which only a statement
   * built without the parser can reach.
   */
  BoundRegularQuery bind(RegularQuery query, CatalogSnapshot snapshot) {
    if (query.singleQueries().size() > 1) {
      throw UnsupportedSyntax.UNION.at(query.singleQueries().get(1).span());
    }
    for (SingleQuery single : query.singleQueries()) {
      if (!single.queryParts().isEmpty()) {
        throw UnsupportedSyntax.WITH.at(single.queryParts().getFirst().span());
      }
    }
    List<NormalizedSingleQuery> singleQueries = new ArrayList<>();
    for (SingleQuery single : query.singleQueries()) {
      state.scope.clear();
      singleQueries.add(bindSingleQuery(single));
    }
    return new BoundRegularQuery(
        singleQueries,
        singleQueries.getFirst().statementResult(),
        new BindingDependencies(snapshot.version(), state.registry.version()));
  }

  /** Native {@code saveScope}: an independent copy of the current variable scope. */
  BinderScope saveScope() {
    return state.scope.copy();
  }

  /** Native {@code restoreScope}: the scope holds exactly {@code saved}'s variables again. */
  void restoreScope(BinderScope saved) {
    state.scope.restore(saved);
  }

  private NormalizedSingleQuery bindSingleQuery(SingleQuery single) {
    List<MatchBinder.Bound> clauses = new ArrayList<>();
    for (ReadingClause clause : single.readingClauses()) {
      clauses.add(bindReadingClause(clause));
    }
    ProjectionBinder.Bound projection = projections.bindReturnClause(single.returnClause());

    MatchBinder.Bound match = mergeMatchClauses(clauses);
    if (match != null) {
      for (QueryGraphState graph : match.collection.graphs) {
        pruneLabels(graph);
      }
      match.predicate = match.predicate == null ? null : republishPatterns(match.predicate);
    }
    OptionalLong skip = rowCount(projection.skip());
    OptionalLong limit = rowCount(projection.limit());
    if (match != null && match.predicate != null) {
      AggregateFunctionExpression aggregate = firstAggregate(match.predicate);
      if (aggregate != null) {
        throw new BinderException(
            "Cannot evaluate expression with type AGGREGATE_FUNCTION.", aggregate.span());
      }
    }
    if (!projection.body().hasAggregates()) {
      for (BoundExpression key : projection.body().orderByExpressions()) {
        AggregateFunctionExpression aggregate = firstAggregate(key);
        if (aggregate != null) {
          throw new BinderException(
              "Cannot evaluate expression with type AGGREGATE_FUNCTION.", aggregate.span());
        }
      }
    }
    BoundProjectionBody body = solveDefaultTypes(republishPatterns(projection.body()), skip, limit);
    if (match != null && match.predicate != null) {
      requireEvaluableValues(match.predicate, "WHERE predicate");
    }
    requireEvaluableProjection(body);

    List<BoundStatementResult.Column> columns = new ArrayList<>();
    for (int i = 0; i < body.projectionExpressions().size(); i++) {
      BoundExpression expression = body.projectionExpressions().get(i);
      columns.add(
          new BoundStatementResult.Column(
              projection.columnNames().get(i),
              expression.type(),
              expression.nullable(),
              expression));
    }
    BoundStatementResult result = new BoundStatementResult(columns);
    List<BoundReadingClause> readingClauses =
        match == null
            ? List.of()
            : List.of(
                new BoundMatchClause(
                    match.collection.snapshot(), Optional.ofNullable(match.predicate), match.type));
    return new NormalizedSingleQuery(
        List.of(new NormalizedQueryPart(readingClauses, body, Optional.empty())), result);
  }

  /** Native {@code bindReadingClause}: one case per reading-clause kind. */
  private MatchBinder.Bound bindReadingClause(ReadingClause clause) {
    return switch (clause) {
      case MatchClause match -> matches.bindMatchClause(match);
    };
  }

  /** Native {@code NormalizedQueryPartMatchRewriter}: one leading clause absorbs the others. */
  private MatchBinder.Bound mergeMatchClauses(List<MatchBinder.Bound> clauses) {
    if (clauses.isEmpty()) {
      return null;
    }
    MatchBinder.Bound leading = clauses.get(0);
    for (int i = 1; i < clauses.size(); i++) {
      MatchBinder.Bound other = clauses.get(i);
      leading.collection.merge(other.collection);
      leading.predicate = expressions.combineAnd(leading.predicate, other.predicate);
    }
    return leading;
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
              function.span());
      case AggregateFunctionExpression aggregate ->
          new AggregateFunctionExpression(
              aggregate.uniqueName(),
              aggregate.overload(),
              republishPatterns(aggregate.children()),
              aggregate.alias(),
              aggregate.span());
      case PropertyExpression property -> property;
      case LiteralExpression literal -> literal;
      case BoundExpression.VariableExpression variable -> variable;
      case BoundExpression.LambdaExpression lambda ->
          lambda.isBound()
              ? lambda.bound(lambda.variables(), republishPatterns(lambda.body()))
              : lambda;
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

  /** Native {@code ExpressionUtil::evaluateAsSkipLimit}: a non-negative integer literal. */
  private static OptionalLong rowCount(Optional<ProjectionBinder.RowCount> rowCount) {
    if (rowCount.isEmpty()) {
      return OptionalLong.empty();
    }
    BoundValue value = rowCount.get().value();
    if (value instanceof BoundValue.NullValue) {
      // Native reaches an UNREACHABLE_CODE assertion for an untyped NULL row count.
      UnsupportedExpressions.reject("NULL as a SKIP/LIMIT row count");
    }
    if (value instanceof BoundValue.Int64Value int64 && int64.value() >= 0) {
      return OptionalLong.of(int64.value());
    }
    throw new BinderException(SKIP_LIMIT_VALUE, rowCount.get().span());
  }

  private static AggregateFunctionExpression firstAggregate(BoundExpression expression) {
    if (expression instanceof AggregateFunctionExpression aggregate) {
      return aggregate;
    }
    for (BoundExpression child : expression.children()) {
      AggregateFunctionExpression found = firstAggregate(child);
      if (found != null) {
        return found;
      }
    }
    return null;
  }

  /**
   * Native {@code DefaultTypeSolver}: projected and ordering expressions still typed {@code ANY}
   * (untyped NULL literals) become {@code STRING}. Native casts the shared object, so every list
   * holding the same expression sees the new type.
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
      ExpressionBinder.requireNotResultOnly(expression, "ordering, grouping, or DISTINCT key");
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
