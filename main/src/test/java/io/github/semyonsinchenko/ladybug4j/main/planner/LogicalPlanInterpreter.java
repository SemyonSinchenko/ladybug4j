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
import io.github.semyonsinchenko.ladybug4j.planner.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Accumulate;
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
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.SemiMasker;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.SemiMaskPosition;
import io.github.semyonsinchenko.ladybug4j.planner.SemiMaskTargets;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;

/**
 * A test-only row-at-a-time interpreter of logical plans (design D9): flat rows keyed by unique
 * name, bag semantics, factorization ignored (flatten and multiplicity reducer are identities). It
 * exists to show that plan structure preserves results before any optimizer or physical runtime
 * exists; it is not an execution engine.
 *
 * <p>Each run also reports {@link WorkCounters}, reference measurements of logical work. Semi masks
 * follow native dependency order: the side holding the maskers runs first, and the masks restrict
 * the resolved target scans and extensions of the other side. Pushed predicates are zone- map hints
 * and change nothing here; the filters above them still apply.
 */
final class LogicalPlanInterpreter {

  /** The rows and counters of one run. */
  record Run(List<Map<String, Object>> rows, WorkCounters counters) {}

  /**
   * Logical work of one run: rows each operator ID emitted, property values read (one per emitted
   * scan or extension row and scanned property), relationship edges expanded after masking, and
   * rows passed through flattens.
   */
  record WorkCounters(
      long[] rowsPerOperator, long propertyValuesRead, long edgesExpanded, long flattenedRows) {

    @Override
    public boolean equals(Object other) {
      return other instanceof WorkCounters that
          && Arrays.equals(rowsPerOperator, that.rowsPerOperator)
          && propertyValuesRead == that.propertyValuesRead
          && edgesExpanded == that.edgesExpanded
          && flattenedRows == that.flattenedRows;
    }

    @Override
    public int hashCode() {
      return Objects.hash(
          Arrays.hashCode(rowsPerOperator), propertyValuesRead, edgesExpanded, flattenedRows);
    }

    @Override
    public String toString() {
      return "WorkCounters[rows="
          + Arrays.toString(rowsPerOperator)
          + ", propertyValuesRead="
          + propertyValuesRead
          + ", edgesExpanded="
          + edgesExpanded
          + ", flattenedRows="
          + flattenedRows
          + "]";
    }
  }

  private static final BoundStatementResult NO_RESULT = new BoundStatementResult(List.of());

  private final InMemoryGraph graph;
  private final LogicalPlan plan;
  private final int[] subtreeSize;
  private final long[] rowsPerOperator;
  private final Map<Integer, Set<Object>> masks = new HashMap<>();
  private long propertyValuesRead;
  private long edgesExpanded;
  private long flattenedRows;

  private LogicalPlanInterpreter(LogicalPlan plan, InMemoryGraph graph) {
    this.graph = graph;
    this.plan = plan;
    this.subtreeSize = new int[plan.operators().size()];
    this.rowsPerOperator = new long[plan.operators().size()];
    size(plan.root(), 0);
  }

  private int size(LogicalOperator operator, int id) {
    int next = id + 1;
    for (LogicalOperator child : operator.children()) {
      next = size(child, next) + next;
    }
    subtreeSize[id] = next - id;
    return next - id;
  }

  /** Runs {@code plan} on {@code graph}. */
  static Run run(LogicalPlan plan, InMemoryGraph graph) {
    LogicalPlanInterpreter interpreter = new LogicalPlanInterpreter(plan, graph);
    List<Map<String, Object>> rows = interpreter.run(0);
    return new Run(
        rows,
        new WorkCounters(
            interpreter.rowsPerOperator.clone(),
            interpreter.propertyValuesRead,
            interpreter.edgesExpanded,
            interpreter.flattenedRows));
  }

  /** The plan's result rows in column order. */
  static List<List<Object>> execute(LogicalPlan plan, InMemoryGraph graph) {
    List<List<Object>> result = new ArrayList<>();
    for (Map<String, Object> row : run(plan, graph).rows()) {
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
    return run(new LogicalPlan(operator, NO_RESULT), graph).rows();
  }

  private int childId(int id, int child) {
    int result = id + 1;
    for (int i = 0; i < child; i++) {
      result += subtreeSize[result];
    }
    return result;
  }

  private List<Map<String, Object>> run(int id) {
    List<Map<String, Object>> out = evaluate(id, plan.operator(id));
    rowsPerOperator[id] += out.size();
    return out;
  }

  private List<Map<String, Object>> evaluate(int id, LogicalOperator operator) {
    return switch (operator) {
      case ScanNodeTable scan -> scan(id, scan);
      case Extend extend -> extend(id, extend, run(childId(id, 0)));
      case NodeLabelFilter filter -> {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : run(childId(id, 0))) {
          InternalId nodeId = (InternalId) row.get(filter.nodeId().uniqueName());
          if (filter.tableIds().contains(nodeId.tableId())) {
            out.add(row);
          }
        }
        yield out;
      }
      case Flatten ignored -> {
        List<Map<String, Object>> out = run(childId(id, 0));
        flattenedRows += out.size();
        yield out;
      }
      case MultiplicityReducer ignored -> run(childId(id, 0));
      case Accumulate ignored -> run(childId(id, 0));
      case SemiMasker masker -> {
        List<Map<String, Object>> out = run(childId(id, 0));
        Set<Object> keys = new HashSet<>();
        for (Map<String, Object> row : out) {
          keys.add(row.get(masker.key().uniqueName()));
        }
        for (int target : SemiMaskTargets.resolve(plan, id)) {
          masks.merge(
              target,
              keys,
              (previous, next) -> {
                Set<Object> both = new HashSet<>(previous);
                both.retainAll(next);
                return both;
              });
        }
        yield out;
      }
      case Filter filter -> {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : run(childId(id, 0))) {
          if (RowValues.keeps(RowValues.evaluate(filter.predicate(), row))) {
            out.add(row);
          }
        }
        yield out;
      }
      case Projection projection -> {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : run(childId(id, 0))) {
          Map<String, Object> projected = new HashMap<>();
          for (BoundExpression expression : projection.expressions()) {
            projected.put(expression.uniqueName(), RowValues.evaluate(expression, row));
          }
          out.add(projected);
        }
        yield out;
      }
      case Aggregate aggregate -> aggregate(aggregate, run(childId(id, 0)));
      case Distinct distinct -> {
        Set<List<Object>> seen = new LinkedHashSet<>();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : run(childId(id, 0))) {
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
        List<Map<String, Object>> out = new ArrayList<>(run(childId(id, 0)));
        out.sort(order(orderBy.keys(), orderBy.ascending()));
        yield window(out, orderBy.skip(), orderBy.limit());
      }
      case Limit limit -> window(run(childId(id, 0)), limit.skip(), limit.limit());
      case HashJoin join -> hashJoin(id, join);
      case Intersect intersect -> intersect(id, intersect);
      case CrossProduct ignored -> {
        List<Map<String, Object>> out = new ArrayList<>();
        List<Map<String, Object>> probe = run(childId(id, 0));
        List<Map<String, Object>> build = run(childId(id, 1));
        for (Map<String, Object> left : probe) {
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

  /** Skip, then limit. */
  private static List<Map<String, Object>> window(
      List<Map<String, Object>> input, OptionalLong skip, OptionalLong limit) {
    int from = (int) Math.min(input.size(), skip.orElse(0));
    int remaining = input.size() - from;
    int count = (int) Math.min(remaining, limit.orElse(remaining));
    return input.subList(from, from + count);
  }

  /** A chosen primary-key scan emits only the matching row; its index probe reads no value. */
  private List<Map<String, Object>> scan(int id, ScanNodeTable scan) {
    List<Map<String, Object>> out = new ArrayList<>();
    Set<Object> mask = masks.get(id);
    Object key =
        scan.primaryKeyScan().map(pk -> RowValues.evaluate(pk.value(), Map.of())).orElse(null);
    for (long tableId : scan.tableIds()) {
      List<Map<String, Object>> tableRows = graph.rows(tableId);
      for (int offset = 0; offset < tableRows.size(); offset++) {
        InternalId nodeId = new InternalId(tableId, offset);
        if (mask != null && !mask.contains(nodeId)) {
          continue;
        }
        if (scan.primaryKeyScan().isPresent()
            && !key.equals(
                tableRows.get(offset).get(scan.primaryKeyScan().get().key().propertyName()))) {
          continue;
        }
        Map<String, Object> row = new HashMap<>();
        row.put(scan.node().internalId().uniqueName(), nodeId);
        for (PropertyExpression property : scan.properties()) {
          row.put(property.uniqueName(), tableRows.get(offset).get(property.propertyName()));
        }
        propertyValuesRead += scan.properties().size();
        out.add(row);
      }
    }
    return out;
  }

  private List<Map<String, Object>> extend(int id, Extend extend, List<Map<String, Object>> input) {
    List<Map<String, Object>> out = new ArrayList<>();
    Set<Object> mask = masks.get(id);
    String boundKey = extend.boundNode().internalId().uniqueName();
    String nbrKey = extend.nbrNode().internalId().uniqueName();
    boolean forward = extend.direction() != ExtendDirection.BWD;
    boolean backward = extend.direction() != ExtendDirection.FWD;
    for (Map<String, Object> row : input) {
      Object bound = row.get(boundKey);
      for (CatalogEntry entry : extend.rel().entries()) {
        for (Edge edge : graph.edges(entry.oid().value())) {
          if (forward && edge.src().equals(bound) && (mask == null || mask.contains(edge.dst()))) {
            out.add(extended(row, nbrKey, edge.dst(), extend, edge));
          }
          if (backward && edge.dst().equals(bound) && (mask == null || mask.contains(edge.src()))) {
            out.add(extended(row, nbrKey, edge.src(), extend, edge));
          }
        }
      }
    }
    edgesExpanded += out.size();
    propertyValuesRead += (long) out.size() * extend.properties().size();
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

  /** The side holding the semi maskers runs first, as native dependency order requires. */
  private List<Map<String, Object>> hashJoin(int id, HashJoin join) {
    if (join.joinType() != JoinType.INNER) {
      throw new AssertionError("only INNER joins are interpreted, got " + join.joinType());
    }
    boolean probeFirst = join.sipInfo().position() == SemiMaskPosition.ON_PROBE;
    List<Map<String, Object>> probeRows = probeFirst ? run(childId(id, 0)) : null;
    Map<List<Object>, List<Map<String, Object>>> table = new HashMap<>();
    for (Map<String, Object> row : run(childId(id, 1))) {
      table.computeIfAbsent(keys(row, join.joinNodeIds()), ignored -> new ArrayList<>()).add(row);
    }
    if (!probeFirst) {
      probeRows = run(childId(id, 0));
    }
    List<Map<String, Object>> out = new ArrayList<>();
    for (Map<String, Object> probe : probeRows) {
      for (Map<String, Object> build :
          table.getOrDefault(keys(probe, join.joinNodeIds()), List.of())) {
        Map<String, Object> row = new HashMap<>(probe);
        row.putAll(build);
        out.add(row);
      }
    }
    return out;
  }

  private List<Map<String, Object>> intersect(int id, Intersect intersect) {
    boolean probeFirst = intersect.sipInfo().position() == SemiMaskPosition.ON_PROBE;
    List<Map<String, Object>> probeRows = probeFirst ? run(childId(id, 0)) : null;
    List<Map<List<Object>, Map<Object, List<Map<String, Object>>>>> builds = new ArrayList<>();
    for (int i = 0; i < intersect.builds().size(); i++) {
      Map<List<Object>, Map<Object, List<Map<String, Object>>>> byKey = new HashMap<>();
      for (Map<String, Object> row : run(childId(id, i + 1))) {
        byKey
            .computeIfAbsent(
                keys(row, List.of(intersect.keyNodeIds().get(i))), ignored -> new LinkedHashMap<>())
            .computeIfAbsent(
                row.get(intersect.intersectNodeId().uniqueName()), ignored -> new ArrayList<>())
            .add(row);
      }
      builds.add(byKey);
    }
    if (!probeFirst) {
      probeRows = run(childId(id, 0));
    }
    List<Map<String, Object>> out = new ArrayList<>();
    for (Map<String, Object> probe : probeRows) {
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
