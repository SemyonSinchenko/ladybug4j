package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BindingDependencies;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundCallClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PathExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.SubqueryExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundProjectionBody;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundReadingClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundUnwindClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedSingleQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterSignature;
import io.github.semyonsinchenko.ladybug4j.binder.spi.TableFunction;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.internal.CatalogNames;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.TypeSupport;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.TypeAdmission;
import io.github.semyonsinchenko.ladybug4j.function.CastRules;
import io.github.semyonsinchenko.ladybug4j.function.TableFunctions;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyShape;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.parser.model.MatchClauseType;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.parser.query.CallClause;
import io.github.semyonsinchenko.ladybug4j.parser.query.MatchClause;
import io.github.semyonsinchenko.ladybug4j.parser.query.QueryPart;
import io.github.semyonsinchenko.ladybug4j.parser.query.ReadingClause;
import io.github.semyonsinchenko.ladybug4j.parser.query.RegularQuery;
import io.github.semyonsinchenko.ladybug4j.parser.query.SingleQuery;
import io.github.semyonsinchenko.ladybug4j.parser.query.UnwindClause;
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
   * Native {@code bindQuery}: binds every single query with a cleared scope, then checks that the
   * single queries of a {@code UNION} have the same number of columns, each of the first one's
   * type, and are all joined by {@code UNION} or all by {@code UNION ALL}.
   */
  BoundRegularQuery bind(RegularQuery query, CatalogSnapshot snapshot) {
    List<NormalizedSingleQuery> singleQueries = new ArrayList<>();
    for (SingleQuery single : query.singleQueries()) {
      state.scope.clear();
      singleQueries.add(bindSingleQuery(single));
    }
    List<BoundStatementResult.Column> columns =
        new ArrayList<>(singleQueries.getFirst().statementResult().columns());
    for (int i = 1; i < singleQueries.size(); i++) {
      List<BoundStatementResult.Column> other = singleQueries.get(i).statementResult().columns();
      if (other.size() != columns.size()) {
        throw new BinderException(
            ExpressionBinder.BINDER + "The number of columns to union/union all must be the same.",
            query.singleQueries().get(i).span());
      }
      for (int c = 0; c < columns.size(); c++) {
        BoundExpression expression = other.get(c).expression();
        if (!expression.type().equals(columns.get(c).type())) {
          throw new BinderException(
              ExpressionBinder.BINDER
                  + expression.render()
                  + " has data type "
                  + expression.type()
                  + " but "
                  + columns.get(c).type()
                  + " was expected.",
              expression.span());
        }
        if (other.get(c).nullable() && !columns.get(c).nullable()) {
          BoundStatementResult.Column first = columns.get(c);
          columns.set(
              c,
              new BoundStatementResult.Column(
                  first.name(), first.type(), true, first.expression()));
        }
      }
    }
    if (singleQueries.size() > 1) {
      distinctUnionColumns(columns);
    }
    for (int i = 1; i < query.isUnionAll().size(); i++) {
      if (query.isUnionAll().get(i) != query.isUnionAll().getFirst()) {
        throw new BinderException(
            ExpressionBinder.BINDER + "Union and union all can not be used together.",
            query.span());
      }
    }
    return new BoundRegularQuery(
        singleQueries,
        new BoundStatementResult(columns),
        new BindingDependencies(snapshot.version(), state.registry.version()),
        ParameterSignature.of(state.parameterNames, state.parameters),
        state.valueDependent,
        !query.isUnionAll().isEmpty() && query.isUnionAll().getFirst());
  }

  /**
   * A union's columns line up by position, so each is its own expression: a column whose expression
   * an earlier column already projects (`RETURN m.score AS c0, m.score AS c1`) becomes a fresh
   * variable of its type under its name. Native maps the arms by expression and repeats the first
   * column's value of every arm.
   */
  private void distinctUnionColumns(List<BoundStatementResult.Column> columns) {
    java.util.Set<String> seen = new java.util.HashSet<>();
    for (int c = 0; c < columns.size(); c++) {
      BoundStatementResult.Column column = columns.get(c);
      if (seen.add(column.expression().uniqueName())) {
        continue;
      }
      BoundExpression fresh =
          new BoundExpression.VariableExpression(
              state.uniqueName(column.name()),
              column.name(),
              column.type(),
              column.name(),
              column.expression().span());
      columns.set(
          c,
          new BoundStatementResult.Column(column.name(), column.type(), column.nullable(), fresh));
      seen.add(fresh.uniqueName());
    }
  }

  /** Native {@code saveScope}: an independent copy of the current variable scope. */
  BinderScope saveScope() {
    return state.scope.copy();
  }

  /** Native {@code restoreScope}: the scope holds exactly {@code saved}'s variables again. */
  void restoreScope(BinderScope saved) {
    state.scope.restore(saved);
  }

  /**
   * One bound reading clause before the rewriters run: a match, an unwind, or a table function
   * call.
   */
  private sealed interface Clause permits Matched, Unwound, Called {}

  private record Called(BoundCallClause call) implements Clause {}

  private record Matched(MatchBinder.Bound bound) implements Clause {}

  /**
   * An unwind; {@code node} is the query node an unwound {@code collect(n)} list binds its alias
   * to, or null, and {@code fields} read each of its element's fields in order.
   */
  private record Unwound(
      BoundExpression in,
      BoundExpression.VariableExpression out,
      NodeState node,
      List<BoundExpression> fields)
      implements Clause {}

  /** One bound query part before the bound-statement rewriters run. */
  private record BoundPart(
      List<Clause> clauses,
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
      List<Clause> clauses = bindReadingClauses(part.readingClauses());
      ProjectionBinder.BoundWith with = projections.bindWithClause(part);
      parts.add(new BoundPart(clauses, with.projection(), with.predicate()));
    }
    List<Clause> finalClauses = bindReadingClauses(single.readingClauses());
    ProjectionBinder.Bound returned = projections.bindReturnClause(single.returnClause());
    parts.add(new BoundPart(finalClauses, returned, Optional.empty()));

    List<WithProjectionRewriter.Part> rewriterInput = new ArrayList<>();
    for (BoundPart part : parts) {
      List<BoundExpression> readingPredicates = new ArrayList<>();
      for (Clause clause : part.clauses()) {
        switch (clause) {
          case Matched matched -> {
            if (matched.bound().predicate != null) {
              readingPredicates.add(matched.bound().predicate);
            }
          }
          // Native PropertyCollector::visitUnwind collects the unwound expression.
          case Unwound unwound -> readingPredicates.add(unwound.in());
          case Called called -> called.call().predicate().ifPresent(readingPredicates::add);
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
      for (Clause clause : parts.get(i).clauses()) {
        if (clause instanceof Unwound unwound) {
          requireEvaluableValues(unwound.in(), "UNWIND expression");
        }
        if (clause instanceof Called called && called.call().predicate().isPresent()) {
          requireEvaluableValues(called.call().predicate().get(), "CALL predicate");
        }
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
      // Matches keep their order among the part's unwinds; merged matches keep the first's place.
      java.util.Iterator<MatchBinder.Bound> normalizedMatches = matches.get(i).iterator();
      boolean merged = matches.get(i).size() < matchCount(parts.get(i).clauses());
      boolean firstMatch = true;
      for (Clause clause : parts.get(i).clauses()) {
        switch (clause) {
          case Matched _ -> {
            if (merged && !firstMatch) {
              continue;
            }
            firstMatch = false;
            MatchBinder.Bound match = normalizedMatches.next();
            readingClauses.add(
                new BoundMatchClause(
                    match.collection.snapshot(), Optional.ofNullable(match.predicate), match.type));
          }
          case Unwound unwound ->
              readingClauses.add(
                  new BoundUnwindClause(
                      republishPatterns(unwound.in()),
                      unwound.out(),
                      Optional.ofNullable(unwound.node()).map(NodeState::snapshot),
                      unwound.fields()));
          case Called called -> {
            BoundCallClause call = called.call();
            readingClauses.add(
                new BoundCallClause(
                    call.functionName(),
                    call.columns(),
                    call.rows(),
                    call.predicate().map(this::republishPatterns)));
          }
        }
      }
      normalized.add(new NormalizedQueryPart(readingClauses, bodies.get(i), predicates.get(i)));
    }
    return new NormalizedSingleQuery(normalized, new BoundStatementResult(columns));
  }

  private List<Clause> bindReadingClauses(List<ReadingClause> clauses) {
    List<Clause> bound = new ArrayList<>();
    for (ReadingClause clause : clauses) {
      bound.add(bindReadingClause(clause));
    }
    return bound;
  }

  private static int matchCount(List<Clause> clauses) {
    int count = 0;
    for (Clause clause : clauses) {
      if (clause instanceof Matched) {
        count++;
      }
    }
    return count;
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

  /** Native {@code bindReadingClause}: one case per reading-clause kind. */
  private Clause bindReadingClause(ReadingClause clause) {
    return switch (clause) {
      case MatchClause match -> new Matched(matches.bindMatchClause(match));
      case UnwindClause unwind -> bindUnwind(unwind);
      case CallClause call -> bindCall(call);
    };
  }

  /**
   * Native {@code bindInQueryCall}: the name must be a registered table function, a native catalog
   * function or a plugin without a native entry; its constant arguments give its rows at binding.
   * {@code YIELD} names every output column once, optionally renamed; each output becomes a new
   * variable, and the clause's {@code WHERE} binds over them.
   */
  private Clause bindCall(CallClause clause) {
    ParsedFunctionExpression function = (ParsedFunctionExpression) clause.function();
    String typedName = function.functionName();
    SourceSpan span = function.span();
    String name = typedName.toUpperCase(java.util.Locale.ROOT);
    Optional<String> kind = state.registry.nativeEntryKind(typedName);
    Optional<TableFunction> registered = state.tableFunctions.lookup(name);
    if (kind.isEmpty() && registered.isEmpty()) {
      throw new BinderException(
          ExpressionBinder.CATALOG + "function " + typedName + " does not exist.", span);
    }
    if (kind.isPresent() && kind.get().equals("STANDALONE_TABLE_FUNCTION_ENTRY")) {
      throw TableFunctions.reject(name);
    }
    if (kind.isPresent() && !kind.get().equals("TABLE_FUNCTION_ENTRY")) {
      throw new BinderException(
          ExpressionBinder.BINDER + typedName + " is not a table or algorithm function.", span);
    }
    List<BoundExpression> arguments = new ArrayList<>();
    for (var child : function.children()) {
      arguments.add(expressions.bind(child));
    }
    if (registered.isEmpty()) {
      throw TableFunctions.reject(name);
    }
    TableFunction.Table table;
    try {
      table =
          registered
              .get()
              .call(new BindingTableFunctionCall(state, typedName, List.copyOf(arguments), span));
    } catch (IllegalArgumentException rejected) {
      throw new BinderException(
          ExpressionBinder.BINDER + typedName + ": " + rejected.getMessage(), span);
    }
    List<String> outputs = new ArrayList<>(table.names());
    if (!clause.yieldItems().isEmpty()) {
      java.util.Map<String, String> renamed = new java.util.HashMap<>();
      for (CallClause.YieldItem item : clause.yieldItems()) {
        if (!table.names().contains(item.column())
            || renamed.put(item.column(), item.alias().orElse(item.column())) != null) {
          renamed = null;
          break;
        }
      }
      if (renamed == null || renamed.size() != table.names().size()) {
        throw new BinderException(
            ExpressionBinder.BINDER + "Output variables must all appear in the yield clause.",
            span);
      }
      for (int i = 0; i < outputs.size(); i++) {
        outputs.set(i, renamed.get(outputs.get(i)));
      }
    }
    List<BoundExpression.VariableExpression> columns = new ArrayList<>();
    for (int i = 0; i < outputs.size(); i++) {
      String output = outputs.get(i);
      if (state.scope.contains(output)) {
        throw new BinderException(
            ExpressionBinder.BINDER + "Variable " + output + " already exists.", span);
      }
      BoundExpression.VariableExpression column =
          new BoundExpression.VariableExpression(
              state.uniqueName(output), output, table.types().get(i), output, span);
      state.scope.add(output, column);
      columns.add(column);
    }
    Optional<BoundExpression> predicate = clause.where().map(expressions::bindWhere);
    return new Called(new BoundCallClause(name, columns, table.rows(), predicate));
  }

  /**
   * Native {@code bindUnwindClause}: an {@code ARRAY} is cast to its list, a null literal unwinds
   * as a {@code STRING} list, and any other expression must be a list; the alias is a new variable
   * of the element type. A list whose element type contains {@code ANY} unwinds as native's {@code
   * purgeAny(type, STRING)}. An untyped null parameter, which native unwinds as {@code ANY}, and
   * node or relationship lists, which native binds as query nodes, are not supported.
   */
  private Clause bindUnwind(UnwindClause clause) {
    BoundExpression in = expressions.bind(clause.expression());
    if (in.type().id() == LogicalTypeId.ARRAY) {
      in = expressions.implicitCast(in, LogicalType.list(CastRules.elementType(in.type())));
    }
    if (in instanceof BoundExpression.ParameterExpression && in.type().id() == LogicalTypeId.ANY) {
      UnsupportedTypes.reject("UNWIND of an untyped null parameter " + in.render());
    }
    if (in instanceof LiteralExpression literal
        && literal.value() instanceof BoundValue.NullValue) {
      in = expressions.implicitCast(in, LogicalType.list(LogicalType.STRING));
    } else if (in.type().id() != LogicalTypeId.LIST) {
      throw new BinderException(
          ExpressionBinder.BINDER
              + in.render()
              + " has data type "
              + in.type()
              + " but LIST was expected.",
          in.span());
    } else {
      LogicalType purged = purgeAny(in.type());
      if (!purged.equals(in.type())) {
        in = expressions.implicitCast(in, purged);
      }
    }
    LogicalType element = CastRules.elementType(in.type());
    if (element.id() == LogicalTypeId.RECURSIVE_REL) {
      UnsupportedTypes.reject("UNWIND of a " + element.id() + " list " + in.render());
    }
    String name = clause.alias();
    if (state.scope.contains(name)) {
      throw new BinderException(
          ExpressionBinder.BINDER + "Variable " + name + " already exists.", clause.span());
    }
    BoundExpression.VariableExpression out =
        new BoundExpression.VariableExpression(
            state.uniqueName(name), name, element, name, clause.span());
    List<CatalogEntry> entries =
        in.alias() == null ? null : state.scope.memorizedTableEntries(in.alias());
    if (entries == null || element.id() != LogicalTypeId.NODE) {
      state.scope.add(name, out);
      return new Unwound(in, out, null, List.of());
    }
    // Native bindUnwindClause binds a later pattern of the alias to a query node over the
    // collected node's tables. Ladybug4j binds the alias itself to that node: the unwind reads its
    // internal ID and properties from each element's fields, so the alias keys, matches and
    // reads as the node it collected.
    NodeState node = matches.replacementNode(name, entries, clause.span());
    state.scope.addNodeReplacement(name, node);
    state.scope.add(name, node.snapshot());
    List<BoundExpression> fields = new ArrayList<>();
    for (LogicalType.StructField field : CastRules.fields(element)) {
      fields.add(expressions.graphValueField(out, field.name(), clause.span()));
    }
    return new Unwound(in, out, node, fields);
  }

  /** Native {@code LogicalTypeUtils::purgeAny} with {@code STRING}: every {@code ANY} replaced. */
  private static LogicalType purgeAny(LogicalType type) {
    if (type.id() == LogicalTypeId.ANY) {
      return LogicalType.STRING;
    }
    if (type.extraTypeInfo() instanceof LogicalType.ListTypeInfo list
        && type.id() == LogicalTypeId.LIST) {
      LogicalType child = purgeAny(list.child());
      return child.equals(list.child()) ? type : LogicalType.list(child);
    }
    return type;
  }

  /**
   * Native {@code NormalizedQueryPartMatchRewriter}: when every reading clause of the part is a
   * plain {@code MATCH}, one leading clause absorbs the others; a part with an optional clause
   * keeps every clause.
   */
  private List<MatchBinder.Bound> normalizeMatchClauses(List<Clause> all) {
    List<MatchBinder.Bound> clauses = new ArrayList<>();
    boolean others = false;
    for (Clause clause : all) {
      switch (clause) {
        case Matched matched -> clauses.add(matched.bound());
        case Unwound _, Called _ -> others = true;
      }
    }
    if (clauses.isEmpty()) {
      return List.of();
    }
    // Native rewrites only a part whose every reading clause is a plain MATCH.
    if (others) {
      return clauses;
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
   * Native {@code QueryGraphLabelAnalyzer::pruneLabel} with {@code throwOnViolate = false},
   * repeated until nothing changes: each node keeps the tables its relationships can connect to,
   * then each relationship keeps the groups that connect its current endpoint tables. Native runs
   * one pass, so a node stays at tables only a relationship group pruned in that pass connected it
   * to; the repetition narrows it further (no row can bind a table no remaining group reaches). The
   * endpoints of a recursive relationship of at least one step keep the tables its groups start or
   * end at; native skips recursive relationships. Entries may become empty.
   */
  private static void pruneLabels(QueryGraphState graph) {
    while (pruneNodes(graph) | pruneRels(graph)) {
      // Each pass only removes entries, so the loop ends.
    }
  }

  private static boolean pruneNodes(QueryGraphState graph) {
    boolean changed = false;
    for (NodeState node : List.copyOf(graph.nodes)) {
      for (RelState rel : graph.rels) {
        // A walk of zero steps ends where it starts, so its endpoints may be any table.
        if (rel.recursive != null && rel.recursive.lowerBound() < 1) {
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
        changed |= node.entries.removeIf(entry -> !candidates.contains(entry.oid().value()));
      }
    }
    return changed;
  }

  private static boolean pruneRels(QueryGraphState graph) {
    boolean changed = false;
    for (RelState rel : graph.rels) {
      // Native pruneRel leaves a recursive relationship's entries untouched: its endpoints are
      // connected transitively through the intermediate node tables, not by a direct overlap.
      if (rel.recursive != null) {
        continue;
      }
      Set<Long> srcTables = tableIds(rel.src.entries);
      Set<Long> dstTables = tableIds(rel.dst.entries);
      changed |=
          rel.entries.removeIf(
              entry -> {
                Set<Long> relSrc = endpointTables(entry, true);
                Set<Long> relDst = endpointTables(entry, false);
                boolean forward = overlaps(srcTables, relSrc) && overlaps(dstTables, relDst);
                boolean backward = overlaps(dstTables, relSrc) && overlaps(srcTables, relDst);
                return !(forward || (rel.undirected && backward));
              });
    }
    return changed;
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
   * relationship reference is replaced by its final state once the patterns stop changing, and a
   * node property's infos by the tables the node finally binds.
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
          countPrimaryKeyAsInternalId(
              aggregate,
              new AggregateFunctionExpression(
                  aggregate.uniqueName(),
                  aggregate.overload(),
                  republishPatterns(aggregate.children()),
                  aggregate.alias(),
                  aggregate.span()));
      case BoundExpression.CaseExpression caseExpression ->
          caseExpression.withChildren(republishPatterns(caseExpression.children()));
      case PropertyExpression property -> {
        NodeState node = state.nodes.get(property.variableUniqueName());
        yield node == null ? property : node.republish(property);
      }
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

  /**
   * Native decides {@code rewritePrimaryKeyToInternalID} while binding {@code COUNT}, before label
   * pruning; a node written without its label that pruning narrows to one table gets the same
   * rewrite here, so it plans like the labelled node. Only an argument {@code bound} read on a node
   * variable in scope where the {@code COUNT} was bound qualifies, as natively: a key carried as a
   * value through a {@code WITH} has no internal ID in scope. The aggregate keeps its unique name,
   * which projections and later parts already reference, and its rendering; only its argument and
   * the overload matched for it change. The count is equal: the key is unique and never null where
   * the node is bound.
   */
  private AggregateFunctionExpression countPrimaryKeyAsInternalId(
      AggregateFunctionExpression bound, AggregateFunctionExpression aggregate) {
    if (!aggregate.overload().name().equals("COUNT")
        || aggregate.children().size() != 1
        || !state.countedNodeProperties.contains(bound.children().getFirst())
        || !(aggregate.children().getFirst() instanceof PropertyExpression property)) {
      return aggregate;
    }
    NodeState node = state.nodes.get(property.variableUniqueName());
    if (node == null) {
      return aggregate;
    }
    BoundExpression internalId = ExpressionBinder.primaryKeyAsInternalId(property, node.snapshot());
    if (internalId == null) {
      return aggregate;
    }
    FunctionOverload overload =
        state
            .registry
            .lookup("COUNT")
            .orElseThrow()
            .matchAggregate(List.of(internalId.type().id()), aggregate.overload().distinct());
    return new AggregateFunctionExpression(
        aggregate.uniqueName(), overload, List.of(internalId), aggregate.alias(), aggregate.span());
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
   * value. A value whose property storage cannot read, whose combined type is {@code ANY}, or whose
   * tables declare different types fails here, after every native binder check. Orders, groups, and
   * deduplicates over {@code TIMESTAMP} values stay unsupported.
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
      // value that is not a pattern variable, has no key.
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
