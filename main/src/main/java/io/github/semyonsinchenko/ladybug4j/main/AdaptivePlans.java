package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundProjectionBody;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedSingleQuery;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.model.ListConstant;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedParameterExpression;
import io.github.semyonsinchenko.ladybug4j.parser.query.ProjectionBody;
import io.github.semyonsinchenko.ladybug4j.parser.query.ProjectionItem;
import io.github.semyonsinchenko.ladybug4j.parser.query.QueryPart;
import io.github.semyonsinchenko.ladybug4j.parser.query.RegularQuery;
import io.github.semyonsinchenko.ladybug4j.parser.query.ReturnClause;
import io.github.semyonsinchenko.ladybug4j.parser.query.SingleQuery;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Adaptive re-planning at a one-row query-part boundary. A {@code WITH} whose items are all {@code
 * collect} or {@code count} results without grouping keys, filter, order, skip or limit yields
 * exactly one row; the query parts up to it form a prefix that runs first, and the rest of the
 * query is bound and planned again with that row's values as parameters, so the planner sees
 * constants where the initial plan saw carried columns. The rest starts with {@code WITH $p AS
 * alias} for each item, so its text-level scoping is the original one.
 *
 * <p>Only values a parameter holds with exactly the item's type are substituted: {@code count}
 * ({@code INT64}) and {@code collect} of {@code BOOL}, {@code INT64}, {@code DOUBLE} or {@code
 * STRING}. A value whose parameter form has another type (an empty list of numbers is typed as a
 * list of strings) makes the execution run its initial plan instead.
 *
 * <p>Lifetime: immutable plan state; a split is cached with its statement's plan.
 */
final class AdaptivePlans {

  private AdaptivePlans() {}

  /** One substituted value: the {@code WITH} alias, its synthetic parameter, and its type. */
  record Constant(String alias, String parameter, LogicalType type) {}

  /**
   * A query split after its one-row part {@code part}: {@code prefix} returns that row, {@code
   * rest} reads it through {@code constants}. {@code reason} names the boundary for plan versions.
   */
  record Split(int part, RegularQuery prefix, RegularQuery rest, List<Constant> constants) {

    String reason() {
      List<String> aliases = new ArrayList<>();
      for (Constant constant : constants) {
        aliases.add(constant.alias());
      }
      return "the one-row WITH of part " + (part + 1) + " (" + String.join(", ", aliases) + ")";
    }
  }

  /** The first one-row split of {@code parsed}, bound as {@code bound}, or {@code null}. */
  static Split split(RegularQuery parsed, BoundStatement bound) {
    if (!(bound instanceof BoundRegularQuery regular)
        || regular.singleQueries().size() != 1
        || parsed.singleQueries().size() != 1) {
      return null;
    }
    SingleQuery single = parsed.singleQueries().getFirst();
    NormalizedSingleQuery normalized = regular.singleQueries().getFirst();
    List<NormalizedQueryPart> parts = normalized.queryParts();
    if (parts.size() != single.queryParts().size() + 1) {
      return null;
    }
    for (int i = 0; i < single.queryParts().size(); i++) {
      List<Constant> constants = constants(parsed, single.queryParts().get(i), parts.get(i));
      if (constants != null && readsAfter(parts, i)) {
        return new Split(
            i, prefix(parsed, single, i), rest(parsed, single, i, constants), constants);
      }
    }
    return null;
  }

  /** The constants of a one-row part, or {@code null} when the part is not one. */
  private static List<Constant> constants(
      RegularQuery parsed, QueryPart part, NormalizedQueryPart bound) {
    BoundProjectionBody body = bound.projectionBody();
    if (!body.groupByExpressions().isEmpty()
        || body.aggregateExpressions().isEmpty()
        || !body.orderByExpressions().isEmpty()
        || body.skip().isPresent()
        || body.limit().isPresent()
        || bound.projectionBodyPredicate().isPresent()
        || part.withWhere().isPresent()) {
      return null;
    }
    List<ProjectionItem> items = part.withProjection().items();
    if (items.size() != body.projectionExpressions().size()) {
      return null;
    }
    Set<String> taken = new HashSet<>(parsed.parameterNames());
    List<Constant> constants = new ArrayList<>();
    for (int i = 0; i < items.size(); i++) {
      ProjectionItem item = items.get(i);
      BoundExpression expression = body.projectionExpressions().get(i);
      if (item.kind() != ProjectionItem.Kind.EXPRESSION
          || item.alias().isEmpty()
          || !(expression instanceof AggregateFunctionExpression aggregate)
          || !substitutable(aggregate)) {
        return null;
      }
      String parameter = item.alias().get();
      while (!taken.add(parameter)) {
        parameter = "_" + parameter;
      }
      constants.add(new Constant(item.alias().get(), parameter, expression.type()));
    }
    return constants;
  }

  private static boolean substitutable(AggregateFunctionExpression aggregate) {
    String name = aggregate.overload().name();
    LogicalType type = aggregate.type();
    if (name.equals("COUNT") || name.equals("COUNT_STAR")) {
      return type.equals(LogicalType.INT64);
    }
    return name.equals("COLLECT")
        && type.id() == LogicalTypeId.LIST
        && listLeaf(type) != null
        && !aggregate.children().isEmpty()
        && aggregate.children().getFirst().type().equals(listLeaf(type));
  }

  /** The element type of a list of a parameter-held scalar, or {@code null}. */
  private static LogicalType listLeaf(LogicalType list) {
    for (LogicalType leaf :
        List.of(
            LogicalType.BOOL,
            LogicalType.INT64,
            LogicalType.of(LogicalTypeId.DOUBLE),
            LogicalType.STRING)) {
      if (list.equals(LogicalType.list(leaf))) {
        return leaf;
      }
    }
    return null;
  }

  /** Whether a part after {@code part} has a reading clause, so re-planning has work to change. */
  private static boolean readsAfter(List<NormalizedQueryPart> parts, int part) {
    for (int i = part + 1; i < parts.size(); i++) {
      if (!parts.get(i).readingClauses().isEmpty()) {
        return true;
      }
    }
    return false;
  }

  /** Parts {@code 0..part} with part {@code part}'s {@code WITH} as the {@code RETURN}. */
  private static RegularQuery prefix(RegularQuery parsed, SingleQuery single, int part) {
    QueryPart last = single.queryParts().get(part);
    SingleQuery prefix =
        new SingleQuery(
            single.queryParts().subList(0, part),
            last.readingClauses(),
            new ReturnClause(last.withProjection(), last.span()),
            single.span());
    return new RegularQuery(List.of(prefix), List.of(), parsed.parameters(), parsed.span());
  }

  /** {@code WITH $p AS alias, ...} followed by the parts after {@code part}. */
  private static RegularQuery rest(
      RegularQuery parsed, SingleQuery single, int part, List<Constant> constants) {
    QueryPart boundary = single.queryParts().get(part);
    List<ProjectionItem> items = new ArrayList<>();
    List<ParsedParameterExpression> parameters = new ArrayList<>(parsed.parameters());
    for (int i = 0; i < constants.size(); i++) {
      Constant constant = constants.get(i);
      ProjectionItem original = boundary.withProjection().items().get(i);
      ParsedParameterExpression parameter =
          new ParsedParameterExpression(
              constant.parameter(), "$" + constant.parameter(), original.span());
      parameters.add(parameter);
      items.add(new ProjectionItem(parameter, Optional.of(constant.alias()), original.span()));
    }
    ProjectionBody with =
        new ProjectionBody(
            false,
            items,
            List.of(),
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            boundary.withProjection().span());
    List<QueryPart> parts = new ArrayList<>();
    parts.add(new QueryPart(List.of(), with, Optional.empty(), boundary.span()));
    parts.addAll(single.queryParts().subList(part + 1, single.queryParts().size()));
    SingleQuery rest =
        new SingleQuery(parts, single.readingClauses(), single.returnClause(), single.span());
    return new RegularQuery(List.of(rest), List.of(), parameters, parsed.span());
  }

  /**
   * {@code values} with the prefix's row bound to the split's parameters, or {@code null} when a
   * value's parameter form does not have the item's type.
   */
  static QueryParameters bind(Split split, ResultBatch row, QueryParameters values) {
    QueryParameters bound = values;
    for (int column = 0; column < split.constants().size(); column++) {
      Constant constant = split.constants().get(column);
      if (row.isNull(0, column)) {
        return null;
      }
      if (constant.type().equals(LogicalType.INT64)) {
        bound = bound.withInt64(constant.parameter(), row.getLong(0, column));
        continue;
      }
      ListConstant list = list(row.nestedView(column), listLeaf(constant.type()));
      if (!list.type().equals(constant.type())) {
        return null;
      }
      bound = bound.withList(constant.parameter(), list);
    }
    return bound;
  }

  /** Row 0 of a list view of {@code leaf} elements, which {@code collect} never leaves null. */
  private static ListConstant list(VectorView view, LogicalType leaf) {
    int start = view.listStart(0);
    int count = view.listEnd(0) - start;
    VectorView elements = view.child(0);
    byte[] kinds = new byte[count + 1];
    int[] sizes = new int[count + 1];
    long[] longs = new long[count + 1];
    double[] doubles = new double[count + 1];
    int[] utf8Ends = new int[count + 1];
    kinds[0] = ListConstant.LIST;
    sizes[0] = count;
    byte[] utf8 = new byte[0];
    int utf8Length = 0;
    LogicalTypeId id = leaf.id();
    for (int i = 0; i < count; i++) {
      int row = start + i;
      int node = i + 1;
      if (id == LogicalTypeId.BOOL) {
        kinds[node] = ListConstant.BOOL;
        longs[node] = elements.getBoolean(row) ? 1 : 0;
      } else if (id == LogicalTypeId.INT64) {
        kinds[node] = ListConstant.INT64;
        longs[node] = elements.getLong(row);
      } else if (id == LogicalTypeId.DOUBLE) {
        kinds[node] = ListConstant.DOUBLE;
        doubles[node] = elements.getDouble(row);
      } else {
        kinds[node] = ListConstant.STRING;
        long from = elements.utf8Start(row);
        byte[] bytes =
            elements
                .data()
                .asSlice(from, elements.utf8End(row) - from)
                .toArray(ValueLayout.JAVA_BYTE);
        if (utf8Length + bytes.length > utf8.length) {
          utf8 = Arrays.copyOf(utf8, Math.max(utf8.length * 2, utf8Length + bytes.length));
        }
        System.arraycopy(bytes, 0, utf8, utf8Length, bytes.length);
        utf8Length += bytes.length;
      }
      utf8Ends[node] = utf8Length;
    }
    return ListConstant.fromNodes(
        kinds, sizes, longs, doubles, Arrays.copyOf(utf8, utf8Length), utf8Ends);
  }
}
