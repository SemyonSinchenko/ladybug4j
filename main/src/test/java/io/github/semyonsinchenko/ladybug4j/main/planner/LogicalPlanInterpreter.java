package io.github.semyonsinchenko.ladybug4j.main.planner;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.function.scalar.ScalarFunctions;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryGraph.Edge;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryGraph.InternalId;
import io.github.semyonsinchenko.ladybug4j.planner.ExtendDirection;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.CrossProduct;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.DummyScan;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.EmptyResult;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Intersect;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Limit;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.MultiplicityReducer;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.NodeLabelFilter;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.OrderBy;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A test-only row-at-a-time interpreter of logical plans (design D9): flat rows keyed by unique
 * name, bag semantics, factorization ignored (flatten and multiplicity reducer are identities). It
 * exists to show that plan structure preserves results before any optimizer or physical runtime
 * exists; it is not an execution engine.
 */
final class LogicalPlanInterpreter {

  private final InMemoryGraph graph;

  private LogicalPlanInterpreter(InMemoryGraph graph) {
    this.graph = graph;
  }

  /** The plan's result rows in column order. */
  static List<List<Object>> execute(LogicalPlan plan, InMemoryGraph graph) {
    List<List<Object>> result = new ArrayList<>();
    for (Map<String, Object> row : rows(plan.root(), graph)) {
      List<Object> columns = new ArrayList<>();
      for (BoundStatementResult.Column column : plan.result().columns()) {
        columns.add(row.get(column.expression().uniqueName()));
      }
      result.add(columns);
    }
    return result;
  }

  /** The rows one operator produces. */
  static List<Map<String, Object>> rows(LogicalOperator operator, InMemoryGraph graph) {
    return new LogicalPlanInterpreter(graph).run(operator);
  }

  private List<Map<String, Object>> run(LogicalOperator operator) {
    return switch (operator) {
      case ScanNodeTable scan -> scan(scan);
      case Extend extend -> extend(extend, run(extend.child()));
      case NodeLabelFilter filter -> {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : run(filter.child())) {
          InternalId id = (InternalId) row.get(filter.nodeId().uniqueName());
          if (filter.tableIds().contains(id.tableId())) {
            out.add(row);
          }
        }
        yield out;
      }
      case Flatten flatten -> run(flatten.child());
      case MultiplicityReducer reducer -> run(reducer.child());
      case Filter filter -> {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : run(filter.child())) {
          if (RowValues.keeps(RowValues.evaluate(filter.predicate(), row))) {
            out.add(row);
          }
        }
        yield out;
      }
      case Projection projection -> {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : run(projection.child())) {
          Map<String, Object> projected = new HashMap<>();
          for (BoundExpression expression : projection.expressions()) {
            projected.put(expression.uniqueName(), RowValues.evaluate(expression, row));
          }
          out.add(projected);
        }
        yield out;
      }
      case Aggregate aggregate -> aggregate(aggregate, run(aggregate.child()));
      case Distinct distinct -> {
        Set<List<Object>> seen = new LinkedHashSet<>();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : run(distinct.child())) {
          List<Object> key = NaiveMatcher.values(row, distinct.keys());
          if (seen.add(key)) {
            Map<String, Object> kept = new HashMap<>();
            for (BoundExpression expression : distinct.keys()) {
              kept.put(expression.uniqueName(), row.get(expression.uniqueName()));
            }
            out.add(kept);
          }
        }
        yield out;
      }
      case OrderBy orderBy -> {
        List<Map<String, Object>> out = new ArrayList<>(run(orderBy.child()));
        out.sort(order(orderBy.keys(), orderBy.ascending()));
        yield out;
      }
      case Limit limit -> {
        List<Map<String, Object>> input = run(limit.child());
        int from = (int) Math.min(input.size(), limit.skip().orElse(0));
        long count = limit.limit().orElse(Long.MAX_VALUE - from);
        yield input.subList(from, (int) Math.min(input.size(), from + count));
      }
      case HashJoin join -> hashJoin(join);
      case Intersect intersect -> intersect(intersect);
      case CrossProduct crossProduct -> {
        List<Map<String, Object>> out = new ArrayList<>();
        List<Map<String, Object>> build = run(crossProduct.build());
        for (Map<String, Object> left : run(crossProduct.probe())) {
          for (Map<String, Object> right : build) {
            Map<String, Object> row = new HashMap<>(left);
            row.putAll(right);
            out.add(row);
          }
        }
        yield out;
      }
      case DummyScan ignored -> List.of(new HashMap<>());
      case EmptyResult ignored -> List.of();
    };
  }

  private List<Map<String, Object>> scan(ScanNodeTable scan) {
    List<Map<String, Object>> out = new ArrayList<>();
    for (long tableId : scan.tableIds()) {
      List<Map<String, Object>> tableRows = graph.rows(tableId);
      for (int offset = 0; offset < tableRows.size(); offset++) {
        Map<String, Object> row = new HashMap<>();
        row.put(scan.node().internalId().uniqueName(), new InternalId(tableId, offset));
        for (PropertyExpression property : scan.properties()) {
          row.put(property.uniqueName(), tableRows.get(offset).get(property.propertyName()));
        }
        out.add(row);
      }
    }
    return out;
  }

  private List<Map<String, Object>> extend(Extend extend, List<Map<String, Object>> input) {
    List<Map<String, Object>> out = new ArrayList<>();
    String boundKey = extend.boundNode().internalId().uniqueName();
    String nbrKey = extend.nbrNode().internalId().uniqueName();
    boolean forward = extend.direction() != ExtendDirection.BWD;
    boolean backward = extend.direction() != ExtendDirection.FWD;
    for (Map<String, Object> row : input) {
      Object bound = row.get(boundKey);
      for (CatalogEntry entry : extend.rel().entries()) {
        for (Edge edge : graph.edges(entry.oid().value())) {
          if (forward && edge.src().equals(bound)) {
            out.add(extended(row, nbrKey, edge.dst(), extend, edge));
          }
          if (backward && edge.dst().equals(bound)) {
            out.add(extended(row, nbrKey, edge.src(), extend, edge));
          }
        }
      }
    }
    return out;
  }

  private static Map<String, Object> extended(
      Map<String, Object> row, String nbrKey, InternalId nbr, Extend extend, Edge edge) {
    Map<String, Object> next = new HashMap<>(row);
    next.put(nbrKey, nbr);
    for (PropertyExpression property : extend.properties()) {
      next.put(
          property.uniqueName(),
          property.isInternalId() ? edge.id() : edge.properties().get(property.propertyName()));
    }
    return next;
  }

  private List<Map<String, Object>> hashJoin(HashJoin join) {
    Map<List<Object>, List<Map<String, Object>>> table = new HashMap<>();
    for (Map<String, Object> row : run(join.build())) {
      table.computeIfAbsent(keys(row, join.joinNodeIds()), ignored -> new ArrayList<>()).add(row);
    }
    List<Map<String, Object>> out = new ArrayList<>();
    for (Map<String, Object> probe : run(join.probe())) {
      for (Map<String, Object> build :
          table.getOrDefault(keys(probe, join.joinNodeIds()), List.of())) {
        Map<String, Object> row = new HashMap<>(probe);
        row.putAll(build);
        out.add(row);
      }
    }
    return out;
  }

  private List<Map<String, Object>> intersect(Intersect intersect) {
    List<Map<List<Object>, Map<Object, List<Map<String, Object>>>>> builds = new ArrayList<>();
    for (int i = 0; i < intersect.builds().size(); i++) {
      Map<List<Object>, Map<Object, List<Map<String, Object>>>> byKey = new HashMap<>();
      for (Map<String, Object> row : run(intersect.builds().get(i))) {
        byKey
            .computeIfAbsent(
                keys(row, List.of(intersect.keyNodeIds().get(i))), ignored -> new LinkedHashMap<>())
            .computeIfAbsent(
                row.get(intersect.intersectNodeId().uniqueName()), ignored -> new ArrayList<>())
            .add(row);
      }
      builds.add(byKey);
    }
    List<Map<String, Object>> out = new ArrayList<>();
    for (Map<String, Object> probe : run(intersect.probe())) {
      List<Map<Object, List<Map<String, Object>>>> matches = new ArrayList<>();
      for (int i = 0; i < builds.size(); i++) {
        matches.add(
            builds
                .get(i)
                .getOrDefault(keys(probe, List.of(intersect.keyNodeIds().get(i))), Map.of()));
      }
      Set<Object> common = new LinkedHashSet<>(matches.getFirst().keySet());
      for (Map<Object, List<Map<String, Object>>> match : matches) {
        common.retainAll(match.keySet());
      }
      for (Object node : common) {
        List<Map<String, Object>> partial = List.of(new HashMap<>(probe));
        for (Map<Object, List<Map<String, Object>>> match : matches) {
          List<Map<String, Object>> next = new ArrayList<>();
          for (Map<String, Object> left : partial) {
            for (Map<String, Object> right : match.get(node)) {
              Map<String, Object> row = new HashMap<>(left);
              row.putAll(right);
              next.add(row);
            }
          }
          partial = next;
        }
        out.addAll(partial);
      }
    }
    return out;
  }

  private List<Map<String, Object>> aggregate(
      Aggregate aggregate, List<Map<String, Object>> input) {
    Map<List<Object>, List<Map<String, Object>>> groups = new LinkedHashMap<>();
    for (Map<String, Object> row : input) {
      groups
          .computeIfAbsent(NaiveMatcher.values(row, aggregate.keys()), ignored -> new ArrayList<>())
          .add(row);
    }
    if (groups.isEmpty() && aggregate.keys().isEmpty()) {
      groups.put(List.of(), List.of());
    }
    List<Map<String, Object>> out = new ArrayList<>();
    for (Map.Entry<List<Object>, List<Map<String, Object>>> group : groups.entrySet()) {
      Map<String, Object> row = new HashMap<>();
      for (int i = 0; i < aggregate.keys().size(); i++) {
        row.put(aggregate.keys().get(i).uniqueName(), group.getKey().get(i));
      }
      for (AggregateFunctionExpression function : aggregate.aggregates()) {
        row.put(function.uniqueName(), count(function, group.getValue()));
      }
      out.add(row);
    }
    return out;
  }

  /** {@code COUNT_STAR} counts rows; {@code COUNT} counts valid (optionally distinct) inputs. */
  static long count(AggregateFunctionExpression aggregate, List<Map<String, Object>> rows) {
    if (aggregate.children().isEmpty()) {
      return rows.size();
    }
    BoundExpression input = aggregate.children().getFirst();
    Set<Object> distinct = new HashSet<>();
    long count = 0;
    for (Map<String, Object> row : rows) {
      Object value = RowValues.evaluate(input, row);
      if (value != null && (!aggregate.distinct() || distinct.add(value))) {
        count++;
      }
    }
    return count;
  }

  private static List<Object> keys(Map<String, Object> row, List<PropertyExpression> keys) {
    List<Object> result = new ArrayList<>();
    for (PropertyExpression key : keys) {
      result.add(row.get(key.uniqueName()));
    }
    return result;
  }

  /** Order by the keys with nulls last; equal keys keep their input order (stable sort). */
  static Comparator<Map<String, Object>> order(
      List<BoundExpression> keys, List<Boolean> ascending) {
    return (left, right) -> {
      for (int i = 0; i < keys.size(); i++) {
        Object a = left.get(keys.get(i).uniqueName());
        Object b = right.get(keys.get(i).uniqueName());
        int order = compare(a, b);
        if (order != 0) {
          return ascending.get(i) || a == null || b == null ? order : -order;
        }
      }
      return 0;
    };
  }

  private static int compare(Object a, Object b) {
    if (a == null || b == null) {
      return a == null ? (b == null ? 0 : 1) : -1;
    }
    return switch (a) {
      case Long l -> Long.compare(l, (Long) b);
      case Boolean bool -> Boolean.compare(bool, (Boolean) b);
      case RowValues.Date d -> Integer.compare(d.days(), ((RowValues.Date) b).days());
      case RowValues.Str s ->
          ScalarFunctions.compareBytes(
              MemorySegment.ofArray(s.bytes()),
              s.bytes().length,
              MemorySegment.ofArray(((RowValues.Str) b).bytes()),
              ((RowValues.Str) b).bytes().length);
      default -> throw new AssertionError("unordered value " + a);
    };
  }
}
