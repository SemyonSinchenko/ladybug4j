package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.parser.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.parser.UnsupportedSyntax;
import io.github.semyonsinchenko.ladybug4j.parser.expression.LiteralValue;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedLiteralExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedVariableExpression;
import io.github.semyonsinchenko.ladybug4j.parser.query.ProjectionBody;
import io.github.semyonsinchenko.ladybug4j.parser.query.ProjectionItem;
import io.github.semyonsinchenko.ladybug4j.parser.query.ReturnClause;
import io.github.semyonsinchenko.ladybug4j.parser.query.SortItem;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Port of native {@code bind_projection_clause.cpp} at {@code v0.22.1} for {@code RETURN}:
 * projection items and aliases, aggregate collection, implicit grouping keys extended by pattern
 * internal IDs, nested-aggregate validation, {@code ORDER BY} scoping, and {@code SKIP}/{@code
 * LIMIT} expressions. Native validates the {@code SKIP}/{@code LIMIT} values while planning; they
 * are kept here as {@link RowCount}s and checked when binding finishes.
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
  record RowCount(BoundValue value, SourceSpan span) {}

  /** The bound {@code RETURN}: body, columns, and the pending row counts. */
  record Bound(
      BoundProjectionBody body,
      List<String> columnNames,
      Optional<RowCount> skip,
      Optional<RowCount> limit) {}

  /** The clause that closes a query part with a projection body. */
  enum ProjectionKind {
    RETURN,
    WITH
  }

  /** Native {@code bindReturnClause}. */
  Bound bindReturnClause(ReturnClause clause) {
    return bindProjectionBody(clause.projectionBody(), ProjectionKind.RETURN);
  }

  /**
   * Native {@code bindProjectionBody}: projection items, aggregates and implicit grouping keys,
   * {@code DISTINCT}, {@code ORDER BY}, {@code SKIP}, and {@code LIMIT} of a {@code RETURN} or a
   * {@code WITH}. {@code WITH} has no supported semantics yet and is rejected with the parser's
   * {@code WITH} syntax code.
   */
  Bound bindProjectionBody(ProjectionBody body, ProjectionKind kind) {
    switch (kind) {
      case RETURN -> {}
      case WITH -> throw UnsupportedSyntax.WITH.at(body.span());
    }
    List<BoundExpression> projection = new ArrayList<>();
    List<String> aliases = new ArrayList<>();
    for (ProjectionItem item : body.items()) {
      BoundExpression expression = expressions.bind(item.expression());
      RecursivePath.requireNoPathValue(expression);
      projection.add(expression);
      aliases.add(item.alias().orElse(expression.alias() == null ? "" : expression.alias()));
    }
    List<String> columnNames = new ArrayList<>();
    for (int i = 0; i < projection.size(); i++) {
      columnNames.add(aliases.get(i).isEmpty() ? projection.get(i).render() : aliases.get(i));
    }

    List<BoundExpression> groupBy = new ArrayList<>();
    List<BoundExpression> aggregates = new ArrayList<>();
    for (int i = 0; i < projection.size(); i++) {
      BoundExpression expression = projection.get(i);
      List<BoundExpression> found = aggregatesOf(expression);
      // Native sets the alias on the shared expression object, so every list holding it sees it.
      BoundExpression aliased =
          aliases.get(i).isEmpty() ? expression : expression.withAlias(aliases.get(i));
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
        validateNestedAggregate((AggregateFunctionExpression) aggregate);
      }
      if (!groupBy.isEmpty()) {
        List<BoundExpression> augmented = new ArrayList<>(groupBy);
        for (BoundExpression key : groupBy) {
          if (key instanceof NodeExpression node) {
            augmented.add(node.internalId());
          } else if (key instanceof RelExpression rel) {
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
        addOrderByNamesToScope(body.items(), projection);
        state.bindOrderByAfterAggregate = true;
        bindOrderBy(body.orderBy(), orderBy, ascending);
        state.bindOrderByAfterAggregate = false;
      } else {
        for (int i = 0; i < projection.size(); i++) {
          state.scope.add(aliases.get(i), projection.get(i));
        }
        bindOrderBy(body.orderBy(), orderBy, ascending);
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

  /**
   * Native {@code addOrderByNamesToScope} of {@code v0.22.1}: after aggregation or DISTINCT, ORDER
   * BY sees only the projected items, under their aliases or, when unaliased, their texts. An
   * aliased item is also reachable by its text ({@code RETURN count(*) AS c ORDER BY count(*)}),
   * unless that text is already in scope or reads a variable name this projection re-aliases.
   */
  private void addOrderByNamesToScope(
      List<ProjectionItem> items, List<BoundExpression> projection) {
    state.scope.clear();
    Set<String> projectionAliases = new HashSet<>();
    for (int i = 0; i < projection.size(); i++) {
      ProjectionItem item = items.get(i);
      state.scope.add(item.alias().orElse(item.expression().rawName()), projection.get(i));
      item.alias().ifPresent(projectionAliases::add);
    }
    for (int i = 0; i < projection.size(); i++) {
      ProjectionItem item = items.get(i);
      String text = item.expression().rawName();
      if (item.alias().isEmpty() || state.scope.contains(text)) {
        continue;
      }
      Set<String> names = new HashSet<>();
      collectVariableNames(item.expression(), names);
      if (!Collections.disjoint(names, projectionAliases)) {
        continue;
      }
      state.scope.add(text, projection.get(i));
    }
  }

  private static void collectVariableNames(ParsedExpression expression, Set<String> names) {
    if (expression instanceof ParsedVariableExpression variable) {
      names.add(variable.variableName());
    }
    for (ParsedExpression child : expression.children()) {
      collectVariableNames(child, names);
    }
  }

  private void bindOrderBy(
      List<SortItem> items, List<BoundExpression> orderBy, List<Boolean> ascending) {
    for (SortItem item : items) {
      BoundExpression expression = expressions.bind(item.expression());
      RecursivePath.requireNoPathValue(expression);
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

  /** Native {@code bindSkipLimitExpression}: the bound expression must be a literal. */
  private RowCount bindRowCount(ParsedExpression parsed) {
    if (parsed instanceof ParsedLiteralExpression literal
        && literal.value() instanceof LiteralValue.DoubleValue) {
      // Native binds the DOUBLE literal (one expression ID) and rejects its value while planning.
      state.uniqueName(parsed.rawName());
      return new RowCount(null, parsed.span());
    }
    BoundExpression expression = expressions.bind(parsed);
    if (!(expression instanceof LiteralExpression literal)) {
      throw new BinderException(
          BINDER + "The number of rows to skip/limit must be a parameter/literal expression.",
          expression.span());
    }
    return new RowCount(literal.value(), expression.span());
  }

  /**
   * Native {@code getAggregateExpressions}: aggregates in an expression tree, stopping at an
   * expression whose alias names a scope entry.
   */
  private List<BoundExpression> aggregatesOf(BoundExpression expression) {
    List<BoundExpression> result = new ArrayList<>();
    if (expression.alias() != null
        && !expression.alias().isEmpty()
        && state.scope.contains(expression.alias())) {
      return result;
    }
    if (expression instanceof AggregateFunctionExpression) {
      result.add(expression);
      return result;
    }
    for (BoundExpression child : expression.children()) {
      result.addAll(aggregatesOf(child));
    }
    return result;
  }

  /** Native {@code validateNestedAggregate}. */
  private void validateNestedAggregate(AggregateFunctionExpression aggregate) {
    if (aggregate.children().isEmpty()) {
      return;
    }
    List<BoundExpression> nested = new ArrayList<>();
    collectNestedAggregates(aggregate.children().get(0), nested);
    for (BoundExpression child : nested) {
      String alias = child.alias() == null ? "" : child.alias();
      if (!state.scope.contains(alias)) {
        throw new BinderException(
            BINDER + "Expression " + aggregate.render() + " contains nested aggregation.",
            aggregate.span());
      }
    }
  }

  private static void collectNestedAggregates(
      BoundExpression expression, List<BoundExpression> found) {
    if (expression instanceof AggregateFunctionExpression) {
      found.add(expression);
      return;
    }
    for (BoundExpression child : expression.children()) {
      collectNestedAggregates(child, found);
    }
  }
}
