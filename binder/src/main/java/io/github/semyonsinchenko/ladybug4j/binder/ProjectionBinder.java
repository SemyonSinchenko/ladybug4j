package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundProjectionBody;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.catalog.internal.CatalogNames;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.parser.expression.LiteralValue;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedLiteralExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedPropertyExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedVariableExpression;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.parser.query.ProjectionBody;
import io.github.semyonsinchenko.ladybug4j.parser.query.ProjectionItem;
import io.github.semyonsinchenko.ladybug4j.parser.query.QueryPart;
import io.github.semyonsinchenko.ladybug4j.parser.query.ReturnClause;
import io.github.semyonsinchenko.ladybug4j.parser.query.SortItem;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Port of native {@code bind_projection_clause.cpp} at {@code v0.22.1} for {@code RETURN} and
 * {@code WITH}: projection items, star expansion and aliases, the {@code WITH} checks and scope
 * reset, aggregate collection, implicit grouping keys extended by pattern internal IDs,
 * nested-aggregate validation, {@code ORDER BY} scoping, and {@code SKIP}/{@code LIMIT}
 * expressions. Native validates the {@code SKIP}/{@code LIMIT} values while planning; they are kept
 * here as {@link RowCount}s and checked when binding finishes.
 */
final class ProjectionBinder {

  private static final String BINDER = ExpressionBinder.BINDER;

  /** Native {@code isOrderByKeyTypeSupported} rejects these key types. */
  private static final Set<LogicalTypeId> UNORDERABLE =
      Set.of(
          LogicalTypeId.NODE,
          LogicalTypeId.REL,
          LogicalTypeId.RECURSIVE_REL,
          LogicalTypeId.INTERNAL_ID,
          LogicalTypeId.LIST,
          LogicalTypeId.ARRAY,
          LogicalTypeId.STRUCT,
          LogicalTypeId.MAP,
          LogicalTypeId.UNION,
          LogicalTypeId.POINTER);

  private final BindingState state;
  private final ExpressionBinder expressions;

  ProjectionBinder(BindingState state, ExpressionBinder expressions) {
    this.state = state;
    this.expressions = expressions;
  }

  /**
   * A bound {@code SKIP} or {@code LIMIT} literal whose value is validated after binding; {@code
   * value} is {@code null} for a {@code DOUBLE} literal, which Ladybug4j does not bind as a value.
   */
  /**
   * A bound row count: the literal's or parameter's value, and for a parameter its rendering, which
   * native's message for an untyped null names.
   */
  record RowCount(BoundValue value, SourceSpan span, String parameter) {
    RowCount(BoundValue value, SourceSpan span) {
      this(value, span, null);
    }
  }

  /** The bound {@code RETURN}: body, columns, and the pending row counts. */
  record Bound(
      BoundProjectionBody body,
      List<String> columnNames,
      Optional<RowCount> skip,
      Optional<RowCount> limit) {}

  /** A bound {@code WITH}: its projection and the predicate bound over the new scope. */
  record BoundWith(Bound projection, Optional<BoundExpression> predicate) {}

  /** The clause that closes a query part with a projection body. */
  enum ProjectionKind {
    RETURN,
    WITH
  }

  /**
   * Native {@code BoundProjectionList}: the projected expressions with their aliases, and per item
   * the parsed item it came from, or {@code null} for an item expanded from a star. {@code spans}
   * holds each item's location for diagnostics native reports without one: the item, or its star.
   */
  private record ProjectionList(
      List<BoundExpression> expressions,
      List<String> aliases,
      List<ProjectionItem> parsedItems,
      List<SourceSpan> spans) {}

  /** Native {@code bindReturnClause}. */
  Bound bindReturnClause(ReturnClause clause) {
    ProjectionBody body = clause.projectionBody();
    return bindProjectionBody(body, bindProjectionList(body, ProjectionKind.RETURN));
  }

  /**
   * Native {@code bindWithClause}: the projection list, the alias and unique-name checks, the
   * projection body, the {@code ORDER BY} check, the scope reset to the projected names, and the
   * {@code WHERE} over that scope. Native gives these checks no location; each reports the span
   * chosen by Ladybug4j.
   */
  BoundWith bindWithClause(QueryPart part) {
    ProjectionBody body = part.withProjection();
    ProjectionList list = bindProjectionList(body, ProjectionKind.WITH);
    for (int i = 0; i < list.aliases().size(); i++) {
      if (list.aliases().get(i).isEmpty()) {
        throw new BinderException(
            BINDER + "Expression in WITH must be aliased (use AS).", list.spans().get(i));
      }
    }
    List<String> columnNames = columnNames(list);
    Set<String> seen = new HashSet<>();
    for (int i = 0; i < columnNames.size(); i++) {
      if (!seen.add(columnNames.get(i))) {
        throw new BinderException(
            BINDER
                + "Multiple result columns with the same name "
                + columnNames.get(i)
                + " are not supported.",
            list.spans().get(i));
      }
    }
    Bound bound = bindProjectionBody(body, list);
    if (!body.orderBy().isEmpty() && body.skip().isEmpty() && body.limit().isEmpty()) {
      throw new BinderException(
          BINDER + "In WITH clause, ORDER BY must be followed by SKIP or LIMIT.",
          body.orderBySpan().orElseThrow());
    }
    state.scope.clear();
    List<BoundExpression> projected = bound.body().projectionExpressions();
    for (int i = 0; i < projected.size(); i++) {
      state.scope.add(list.aliases().get(i), projected.get(i));
    }
    Optional<BoundExpression> predicate = part.withWhere().map(expressions::bindWhere);
    return new BoundWith(bound, predicate);
  }

  /**
   * Native {@code bindProjectionList}: binds each item with {@code bindingProjectionList} set, so
   * an aggregate that collides with the scope gets a fresh unique name. A star expands to the scope
   * expressions in insertion order under their scope names, and a property star {@code a.*} to
   * {@link ExpressionBinder#bindPropertyStar}'s expressions without aliases.
   */
  private ProjectionList bindProjectionList(ProjectionBody body, ProjectionKind kind) {
    Map<String, String> outerAggregateNames = state.projectionAggregateNames;
    boolean outerBindingProjectionList = state.bindingProjectionList;
    state.projectionAggregateNames = new HashMap<>();
    state.bindingProjectionList = true;
    try {
      List<BoundExpression> projection = new ArrayList<>();
      List<String> aliases = new ArrayList<>();
      List<ProjectionItem> parsedItems = new ArrayList<>();
      List<SourceSpan> spans = new ArrayList<>();
      for (ProjectionItem item : body.items()) {
        switch (item.kind()) {
          case STAR -> {
            if (state.scope.isEmpty()) {
              throw new BinderException(
                  BINDER + "RETURN or WITH * is not allowed when there are no variables in scope.",
                  item.span());
            }
            List<BoundExpression> scopeExpressions = state.scope.expressions();
            List<String> scopeNames = state.scope.names();
            for (int i = 0; i < scopeExpressions.size(); i++) {
              projection.add(scopeExpressions.get(i));
              aliases.add(scopeNames.get(i));
              parsedItems.add(null);
              spans.add(item.span());
            }
          }
          case EXPRESSION -> {
            if (item.requireExpression() instanceof ParsedPropertyExpression property
                && property.isStar()) {
              // Native rewrites a property star into its expansion; an AS on it is ignored, and
              // each expanded item has no alias.
              for (BoundExpression expanded : expressions.bindPropertyStar(property)) {
                projection.add(expanded);
                aliases.add("");
                parsedItems.add(null);
                spans.add(item.span());
              }
              continue;
            }
            BoundExpression expression = expressions.bind(item.requireExpression());
            if (item.alias().isPresent()
                && expression instanceof AggregateFunctionExpression aggregate
                && aggregate.overload().name().equals("COLLECT")
                && aggregate.children().getFirst() instanceof NodeExpression node) {
              // Native bindAggregateFunctionExpression: an UNWIND of the alias binds its
              // variable to a query node over these tables.
              state.scope.memorizeTableEntries(item.alias().get(), node.entries());
            }
            projection.add(expression);
            aliases.add(item.alias().orElse(defaultAlias(expression, kind)));
            parsedItems.add(item);
            spans.add(item.span());
          }
        }
      }
      return new ProjectionList(projection, aliases, parsedItems, spans);
    } finally {
      state.bindingProjectionList = outerBindingProjectionList;
      state.projectionAggregateNames = outerAggregateNames;
    }
  }

  /**
   * Native {@code Expression::getAlias} of a bound item without {@code AS}. A pattern variable's
   * alias is its name natively; Ladybug4j's scope snapshots leave it unset. That renders the same
   * {@code RETURN} column, so {@code RETURN} keeps the unset alias, but a {@code WITH} item needs
   * the name for its alias check and the next part's scope.
   */
  private static String defaultAlias(BoundExpression expression, ProjectionKind kind) {
    if (expression.alias() != null) {
      return expression.alias();
    }
    return switch (kind) {
      case RETURN -> "";
      case WITH ->
          switch (expression) {
            case NodeExpression node -> node.variableName();
            case RelExpression rel -> rel.variableName();
            case BoundExpression.PathExpression _,
                BoundExpression.PropertyExpression _,
                LiteralExpression _,
                BoundExpression.ParameterExpression _,
                BoundExpression.ScalarFunctionExpression _,
                AggregateFunctionExpression _,
                BoundExpression.VariableExpression _,
                BoundExpression.LambdaExpression _,
                BoundExpression.SubqueryExpression _,
                BoundExpression.CaseExpression _ ->
                "";
          };
    };
  }

  /** Native {@code getColumnNames}: the alias, else the expression text. */
  private static List<String> columnNames(ProjectionList list) {
    List<String> columnNames = new ArrayList<>();
    for (int i = 0; i < list.expressions().size(); i++) {
      String alias = list.aliases().get(i);
      columnNames.add(alias.isEmpty() ? list.expressions().get(i).render() : alias);
    }
    return columnNames;
  }

  /**
   * Native {@code bindProjectionBody}: projection items, aggregates and implicit grouping keys,
   * {@code DISTINCT}, {@code ORDER BY}, {@code SKIP}, and {@code LIMIT} of a {@code RETURN} or a
   * {@code WITH}. Expressions computed by an earlier clause are recognized by identity, as native
   * {@code getScopeExprs} does: a scope lookup returns the stored expression object itself.
   */
  private Bound bindProjectionBody(ProjectionBody body, ProjectionList list) {
    List<BoundExpression> projection = new ArrayList<>(list.expressions());
    List<String> aliases = list.aliases();
    List<String> columnNames = columnNames(list);
    Set<BoundExpression> scopeExpressions = scopeExpressions();

    List<BoundExpression> groupBy = new ArrayList<>();
    List<BoundExpression> aggregates = new ArrayList<>();
    for (int i = 0; i < projection.size(); i++) {
      BoundExpression expression = projection.get(i);
      List<BoundExpression> found = aggregatesOf(expression, scopeExpressions);
      // Native sets each item's alias on the shared expression object, so items projecting one
      // object (WITH a AS k, a AS j) all end with the last alias. Beyond native, each
      // item keeps its own alias on its own copy; the copies keep the unique name.
      String alias = aliases.get(i);
      BoundExpression aliased =
          alias.isEmpty() || alias.equals(expression.alias())
              ? expression
              : expression.withAlias(alias);
      projection.set(i, aliased);
      if (found.isEmpty()) {
        groupBy.add(aliased);
      } else {
        for (BoundExpression aggregate : found) {
          aggregates.add(aggregate == expression ? aliased : aggregate);
        }
      }
    }
    if (!aggregates.isEmpty()) {
      for (BoundExpression aggregate : aggregates) {
        validateNestedAggregate((AggregateFunctionExpression) aggregate, scopeExpressions);
      }
      if (!groupBy.isEmpty()) {
        List<BoundExpression> augmented = new ArrayList<>(groupBy);
        for (BoundExpression key : groupBy) {
          if (key instanceof NodeExpression node) {
            augmented.add(node.internalId());
          } else if (key instanceof RelExpression rel && !rel.isRecursive()) {
            augmented.add(rel.internalId());
          }
        }
        groupBy = augmented;
      }
    } else {
      groupBy = List.of();
    }

    List<BoundExpression> orderBy = new ArrayList<>();
    List<Boolean> ascending = new ArrayList<>();
    if (!body.orderBy().isEmpty()) {
      if (!aggregates.isEmpty() || body.distinct()) {
        state.scope.clear();
        addOrderByNamesToScope(list, projection);
        state.bindOrderByAfterAggregate = true;
        bindOrderBy(body.orderBy(), list, projection, orderBy, ascending);
        state.bindOrderByAfterAggregate = false;
      } else {
        for (int i = 0; i < projection.size(); i++) {
          if (!aliases.get(i).isEmpty()) {
            state.scope.shadow(aliases.get(i), projection.get(i));
          }
        }
        bindOrderBy(body.orderBy(), list, projection, orderBy, ascending);
      }
    }
    Optional<RowCount> skip = body.skip().map(this::bindRowCount);
    Optional<RowCount> limit = body.limit().map(this::bindRowCount);
    BoundProjectionBody bound =
        new BoundProjectionBody(
            body.distinct(),
            projection,
            groupBy,
            aggregates,
            orderBy,
            ascending,
            java.util.OptionalLong.empty(),
            java.util.OptionalLong.empty());
    return new Bound(bound, columnNames, skip, limit);
  }

  /** Native {@code getScopeExprs}: the scope's expression objects, compared by identity. */
  private Set<BoundExpression> scopeExpressions() {
    Set<BoundExpression> result = Collections.newSetFromMap(new IdentityHashMap<>());
    result.addAll(state.scope.expressions());
    return result;
  }

  /**
   * Native {@code addOrderByNamesToScope} of {@code v0.22.1}: after aggregation or DISTINCT, ORDER
   * BY sees only the projected items, under their aliases or, when unaliased, their texts; an item
   * expanded from a star is reachable under its name. An aliased item is also reachable by its text
   * ({@code RETURN count(*) AS c ORDER BY count(*)}), unless that text is already in scope or reads
   * a variable name this projection re-aliases.
   */
  private void addOrderByNamesToScope(ProjectionList list, List<BoundExpression> projection) {
    Set<String> projectionAliases = new HashSet<>();
    for (int i = 0; i < projection.size(); i++) {
      ProjectionItem item = list.parsedItems().get(i);
      if (item == null) {
        String alias = list.aliases().get(i);
        state.scope.add(alias.isEmpty() ? projection.get(i).render() : alias, projection.get(i));
      } else if (item.alias().isPresent()) {
        state.scope.shadow(item.alias().get(), projection.get(i));
        projectionAliases.add(item.alias().get());
      } else {
        state.scope.add(item.requireExpression().rawName(), projection.get(i));
      }
    }
    for (int i = 0; i < projection.size(); i++) {
      ProjectionItem item = list.parsedItems().get(i);
      if (item == null || item.alias().isEmpty()) {
        continue;
      }
      String text = item.requireExpression().rawName();
      if (state.scope.contains(text)) {
        continue;
      }
      Set<String> names = new HashSet<>();
      collectVariableNames(item.requireExpression(), names);
      if (!Collections.disjoint(names, projectionAliases)) {
        continue;
      }
      state.scope.add(text, projection.get(i));
    }
  }

  /** The index of the projection item {@code key} names, or -1; see {@code bindOrderBy}. */
  private static int projectedItem(ParsedExpression key, ProjectionList list) {
    if (key instanceof ParsedVariableExpression variable) {
      for (int i = list.aliases().size() - 1; i >= 0; i--) {
        if (!list.aliases().get(i).isEmpty()
            && CatalogNames.equal(list.aliases().get(i), variable.variableName())) {
          return i;
        }
      }
    }
    for (int i = 0; i < list.parsedItems().size(); i++) {
      ProjectionItem item = list.parsedItems().get(i);
      if (item != null && item.requireExpression().rawName().equals(key.rawName())) {
        return i;
      }
    }
    return -1;
  }

  private static void collectVariableNames(ParsedExpression expression, Set<String> names) {
    if (expression instanceof ParsedVariableExpression variable) {
      names.add(variable.variableName());
    }
    for (ParsedExpression child : expression.children()) {
      collectVariableNames(child, names);
    }
  }

  /**
   * Binds each {@code ORDER BY} key, a key naming a projection item first: a bare name that is an
   * item's alias, then a key written as an item's expression, is that item, as openCypher resolves
   * it ({@code RETURN c + 1 AS k, count(*) AS c ORDER BY c + 1} orders by {@code k}). Native binds
   * the key in its scope instead, where the first binding of a name wins, so it ordered such keys
   * by the replaced variable. Any other key binds in the scope the caller prepared.
   */
  private void bindOrderBy(
      List<SortItem> items,
      ProjectionList list,
      List<BoundExpression> projection,
      List<BoundExpression> orderBy,
      List<Boolean> ascending) {
    for (SortItem item : items) {
      int projected = projectedItem(item.expression(), list);
      // A projected column resolves from the scope; any other subquery key is excluded.
      BoundExpression expression =
          projected >= 0
              ? projection.get(projected)
              : expressions.bindExcludingSubqueries(
                  item.expression(), "an ORDER BY key that is not a projected column");
      if (UNORDERABLE.contains(expression.type().id())) {
        throw new BinderException(
            BINDER
                + "Cannot order by "
                + expression.render()
                + ". Order by "
                + expression.type()
                + " is not supported.",
            item.expression().span());
      }
      orderBy.add(expression);
      ascending.add(item.ascending());
    }
  }

  /**
   * Native {@code bindSkipLimitExpression}: the bound expression must be a literal or a parameter.
   * A parameter's value is read here, as native's {@code evaluateAsSkipLimit} reads it while
   * planning, and the statement becomes value dependent.
   */
  private RowCount bindRowCount(ParsedExpression parsed) {
    if (parsed instanceof ParsedLiteralExpression literal
        && literal.value() instanceof LiteralValue.DoubleValue) {
      // Native binds the DOUBLE literal (one expression ID) and rejects its value while planning.
      state.uniqueName(parsed.rawName());
      return new RowCount(null, parsed.span());
    }
    BoundExpression expression = expressions.bind(parsed);
    if (expression instanceof BoundExpression.ParameterExpression parameter) {
      state.valueDependent = true;
      return new RowCount(
          state.parameters.get(parameter.name()), expression.span(), parameter.render());
    }
    if (!(expression instanceof LiteralExpression literal)) {
      throw new BinderException(
          BINDER + "The number of rows to skip/limit must be a parameter/literal expression.",
          expression.span());
    }
    return new RowCount(literal.value(), expression.span());
  }

  /**
   * Native {@code getAggregateExpressions}: aggregates in an expression tree, stopping at an
   * expression an earlier clause computed.
   */
  private static List<BoundExpression> aggregatesOf(
      BoundExpression expression, Set<BoundExpression> scopeExpressions) {
    List<BoundExpression> result = new ArrayList<>();
    if (scopeExpressions.contains(expression)) {
      return result;
    }
    if (expression instanceof AggregateFunctionExpression) {
      result.add(expression);
      return result;
    }
    for (BoundExpression child : expression.children()) {
      result.addAll(aggregatesOf(child, scopeExpressions));
    }
    return result;
  }

  /**
   * Native {@code validateNestedAggregate}: an aggregate argument must not contain an aggregate,
   * except one an earlier clause computed. Like native {@code NestedAggCollector}, the search
   * neither descends into scope expressions nor into nested aggregates, which were validated when
   * their own clause bound.
   */
  private static void validateNestedAggregate(
      AggregateFunctionExpression aggregate, Set<BoundExpression> scopeExpressions) {
    if (aggregate.children().isEmpty()) {
      return;
    }
    if (containsNestedAggregate(aggregate.children().get(0), scopeExpressions)) {
      throw new BinderException(
          BINDER + "Expression " + aggregate.render() + " contains nested aggregation.",
          aggregate.span());
    }
  }

  private static boolean containsNestedAggregate(
      BoundExpression expression, Set<BoundExpression> scopeExpressions) {
    if (scopeExpressions.contains(expression)) {
      return false;
    }
    if (expression instanceof AggregateFunctionExpression) {
      return true;
    }
    for (BoundExpression child : expression.children()) {
      if (containsNestedAggregate(child, scopeExpressions)) {
        return true;
      }
    }
    return false;
  }
}
