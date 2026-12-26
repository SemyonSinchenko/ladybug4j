package io.github.semyonsinchenko.ladybug4j.main.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.binder.bound.PathSemantic;
import io.github.semyonsinchenko.ladybug4j.binder.bound.RecursiveInfo;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateKind;
import io.github.semyonsinchenko.ladybug4j.function.scalar.ScalarFunctions;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryGraph.Edge;
import io.github.semyonsinchenko.ladybug4j.planner.CorrelatedScans;
import io.github.semyonsinchenko.ladybug4j.planner.SemiMaskTargets;
import io.github.semyonsinchenko.ladybug4j.planner.plan.AccumulateType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.CountChainHop;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ExtendDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinCondition;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Accumulate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CountAntiEdgeChain;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CountExtendChain;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CountRelTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CrossProduct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.DummyScan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.EmptyResult;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ExpressionsScan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Intersect;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Limit;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.MultiplicityReducer;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.NodeLabelFilter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.OrderBy;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.PathPropertyProbe;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.QueryPrimaryKeyLookup;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.RecursiveExtend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.SemiMasker;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskPosition;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RowReferenceEvaluator;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;

/**
 * A test-only row-at-a-time interpreter of logical plans: flat rows keyed by unique name, bag
 * semantics, factorization ignored (flatten and multiplicity reducer are identities). It exists to
 * show that plan structure preserves results before any physical runtime exists; it is not an
 * execution engine.
 *
 * <p>Streaming operators (scan, extend, filters, projection, flatten, multiplicity reducer, semi
 * masker, limit, cross-product and hash-join probes) pull rows lazily, so a limit stops its input
 * early; blocking operators (join builds, accumulate, aggregate, order-by) materialize their input
 * at their first pull. A distinct pulls until its pushed {@code skip + limit} cap of groups. A
 * direct relationship count reads the edge count without expanding edges.
 *
 * <p>Each run also reports {@link WorkCounters}, reference measurements of logical work. Semi masks
 * follow native dependency order: the side holding the maskers runs first, and the masks restrict
 * the resolved target scans and extensions of the other side. Pushed predicates are zone- map hints
 * and change nothing here; the filters above them still apply.
 */
public final class LogicalPlanInterpreter {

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
  private final Map<Integer, Set<Object>> inputMasks = new HashMap<>();
  private final Map<Integer, Set<Object>> outputMasks = new HashMap<>();
  private final Map<Integer, Set<Object>> pathMasks = new HashMap<>();
  private long propertyValuesRead;
  private long edgesExpanded;
  private long flattenedRows;

  /**
   * The rows of each accumulate by operator ID, materialized once: a correlated optional leg's
   * expressions scan and the accumulate's own consumer read the same table.
   */
  private final Map<Integer, List<Map<String, Object>>> accumulated = new HashMap<>();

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
    List<Map<String, Object>> rows = drain(interpreter.pull(0));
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
  public static List<Map<String, Object>> rows(LogicalOperator operator, InMemoryGraph graph) {
    return run(new LogicalPlan(operator, NO_RESULT), graph).rows();
  }

  private int childId(int id, int child) {
    int result = id + 1;
    for (int i = 0; i < child; i++) {
      result += subtreeSize[result];
    }
    return result;
  }

  /**
   * A lazily computed row stream: {@link #compute()} returns the next row or {@code null} at the
   * end, and is never called again after the end.
   */
  private abstract static class Pull implements Iterator<Map<String, Object>> {

    private Map<String, Object> pending;
    private boolean done;

    abstract Map<String, Object> compute();

    @Override
    public boolean hasNext() {
      if (pending == null && !done) {
        pending = compute();
        done = pending == null;
      }
      return pending != null;
    }

    @Override
    public Map<String, Object> next() {
      if (!hasNext()) {
        throw new NoSuchElementException();
      }
      Map<String, Object> row = pending;
      pending = null;
      return row;
    }
  }

  private static List<Map<String, Object>> drain(Iterator<Map<String, Object>> rows) {
    List<Map<String, Object>> out = new ArrayList<>();
    rows.forEachRemaining(out::add);
    return out;
  }

  private static Iterator<Map<String, Object>> once(Map<String, Object> row) {
    return List.of(row).iterator();
  }

  /** The rows of operator {@code id}, counted as its parent pulls them. */
  private Iterator<Map<String, Object>> pull(int id) {
    Iterator<Map<String, Object>> rows = evaluate(id, plan.operator(id));
    return new Pull() {
      @Override
      Map<String, Object> compute() {
        if (!rows.hasNext()) {
          return null;
        }
        rowsPerOperator[id]++;
        return rows.next();
      }
    };
  }

  /** The child's rows, materialized on the first pull of the returned stream. */
  private Iterator<Map<String, Object>> materialized(
      int childId, java.util.function.UnaryOperator<List<Map<String, Object>>> finish) {
    return new Pull() {
      private Iterator<Map<String, Object>> rows;

      @Override
      Map<String, Object> compute() {
        if (rows == null) {
          rows = finish.apply(drain(pull(childId))).iterator();
        }
        return rows.hasNext() ? rows.next() : null;
      }
    };
  }

  /** Streaming operators return lazy streams; blocking ones materialize their input first. */
  private Iterator<Map<String, Object>> evaluate(int id, LogicalOperator operator) {
    return switch (operator) {
      case ScanNodeTable scan -> scan(id, scan);
      case Extend extend -> extend(id, extend);
      case RecursiveExtend extend -> recursiveExtend(id, extend);
      case PathPropertyProbe probe ->
          throw new UnsupportedOperationException(
              "the reference interpreter has no path values: " + probe.printExpressions());
      case NodeLabelFilter filter ->
          filtered(
              pull(childId(id, 0)),
              row ->
                  filter
                      .tableIds()
                      .contains(((InternalId) row.get(filter.nodeId().uniqueName())).tableId()));
      case LogicalOperator.Union union ->
          throw new UnsupportedOperationException(
              "the reference interpreter has no union: " + union.printExpressions());
      case LogicalOperator.Unwind unwind ->
          throw new UnsupportedOperationException(
              "the reference interpreter has no unwind: " + unwind.printExpressions());
      case Flatten ignored -> {
        Iterator<Map<String, Object>> input = pull(childId(id, 0));
        yield new Pull() {
          @Override
          Map<String, Object> compute() {
            if (!input.hasNext()) {
              return null;
            }
            flattenedRows++;
            return input.next();
          }
        };
      }
      case MultiplicityReducer ignored -> pull(childId(id, 0));
      case Accumulate ignored -> accumulatedRows(id).iterator();
      case ExpressionsScan scan -> expressionsScan(scan);
      case SemiMasker masker -> masked(id, masker);
      case Filter filter ->
          filtered(
              pull(childId(id, 0)),
              row -> RowValues.keeps(RowValues.evaluate(filter.predicate(), row)));
      case Projection projection -> {
        Iterator<Map<String, Object>> input = pull(childId(id, 0));
        yield new Pull() {
          @Override
          Map<String, Object> compute() {
            if (!input.hasNext()) {
              return null;
            }
            Map<String, Object> row = input.next();
            Map<String, Object> projected = new HashMap<>();
            for (BoundExpression expression : projection.expressions()) {
              projected.put(expression.uniqueName(), RowValues.evaluate(expression, row));
            }
            return projected;
          }
        };
      }
      case Aggregate aggregate -> materialized(childId(id, 0), rows -> aggregate(aggregate, rows));
      case Distinct distinct -> distinct(id, distinct);
      case OrderBy orderBy ->
          materialized(
              childId(id, 0),
              rows -> {
                List<Map<String, Object>> sorted = new ArrayList<>(rows);
                sorted.sort(order(orderBy.keys(), orderBy.ascending()));
                return window(sorted, orderBy.skip(), orderBy.limit());
              });
      case Limit limit -> limited(pull(childId(id, 0)), limit.skip(), limit.limit());
      case HashJoin join -> hashJoin(id, join);
      case QueryPrimaryKeyLookup lookup -> lookup(id, lookup);
      case Intersect intersect -> intersect(id, intersect);
      case CrossProduct crossProduct -> {
        Iterator<Map<String, Object>> probe = pull(childId(id, 0));
        List<Map<String, Object>> drained = drain(pull(childId(id, 1)));
        List<Map<String, Object>> build =
            drained.isEmpty() && crossProduct.accumulateType() == AccumulateType.OPTIONAL_
                ? List.of(nullRow(crossProduct.build().schema().expressionsInScope()))
                : drained;
        yield new Pull() {
          private Map<String, Object> left;
          private int next = build.size();

          @Override
          Map<String, Object> compute() {
            while (next == build.size()) {
              if (!probe.hasNext()) {
                return null;
              }
              left = probe.next();
              next = 0;
            }
            Map<String, Object> row = new HashMap<>(left);
            row.putAll(build.get(next++));
            return row;
          }
        };
      }
      case CountRelTable count -> once(countRelTable(count));
      case CountExtendChain chain ->
          once(
              countRow(
                  chain.countExpression(),
                  chain.isChain() ? pathsFrom(chain.hops(), null) : treeCount(chain)));
      case CountAntiEdgeChain chain ->
          once(countRow(chain.countExpression(), antiEdgeChain(chain)));
      case DummyScan ignored -> once(new HashMap<>());
      case LogicalOperator.TableFunctionCall call ->
          throw new UnsupportedOperationException("table function calls are not interpreted");
      case EmptyResult ignored -> java.util.Collections.emptyIterator();
    };
  }

  private static Iterator<Map<String, Object>> filtered(
      Iterator<Map<String, Object>> input, java.util.function.Predicate<Map<String, Object>> keep) {
    return new Pull() {
      @Override
      Map<String, Object> compute() {
        while (input.hasNext()) {
          Map<String, Object> row = input.next();
          if (keep.test(row)) {
            return row;
          }
        }
        return null;
      }
    };
  }

  /** Skip, then limit; stops pulling its input once the limit is reached. */
  private static Iterator<Map<String, Object>> limited(
      Iterator<Map<String, Object>> input, OptionalLong skip, OptionalLong limit) {
    return new Pull() {
      private long skipped;
      private long emitted;

      @Override
      Map<String, Object> compute() {
        if (limit.isPresent() && emitted >= limit.getAsLong()) {
          return null;
        }
        while (skipped < skip.orElse(0)) {
          if (!input.hasNext()) {
            return null;
          }
          input.next();
          skipped++;
        }
        if (!input.hasNext()) {
          return null;
        }
        emitted++;
        return input.next();
      }
    };
  }

  /** Skip, then limit, of a materialized list. */
  private static List<Map<String, Object>> window(
      List<Map<String, Object>> input, OptionalLong skip, OptionalLong limit) {
    int from = (int) Math.min(input.size(), skip.orElse(0));
    int remaining = input.size() - from;
    int count = (int) Math.min(remaining, limit.orElse(remaining));
    return input.subList(from, from + count);
  }

  /**
   * First occurrences of each key, in input order. A pushed skip and limit cap the distinct groups
   * at {@code skip + limit}: once that many are found the input is no longer pulled.
   */
  private Iterator<Map<String, Object>> distinct(int id, Distinct distinct) {
    long cap =
        distinct.limit().isPresent()
            ? Math.addExact(distinct.skip().orElse(0), distinct.limit().getAsLong())
            : Long.MAX_VALUE;
    Iterator<Map<String, Object>> input = pull(childId(id, 0));
    return new Pull() {
      private final Set<List<Object>> seen = new LinkedHashSet<>();

      @Override
      Map<String, Object> compute() {
        while (seen.size() < cap && input.hasNext()) {
          Map<String, Object> row = input.next();
          List<Object> key = NaiveMatcher.values(row, distinct.keys());
          if (seen.add(key)) {
            Map<String, Object> kept = new HashMap<>();
            for (BoundExpression expression : distinct.keys()) {
              kept.put(expression.uniqueName(), row.get(expression.uniqueName()));
            }
            return kept;
          }
        }
        return null;
      }
    };
  }

  /** Passes rows through and, at the end of its input, publishes the masks of its targets. */
  private Iterator<Map<String, Object>> masked(int id, SemiMasker masker) {
    Iterator<Map<String, Object>> input = pull(childId(id, 0));
    return new Pull() {
      private final Set<Object> keys = new HashSet<>();

      @Override
      Map<String, Object> compute() {
        if (!input.hasNext()) {
          Map<Integer, Set<Object>> destination =
              switch (masker.targetType()) {
                case RECURSIVE_EXTEND_INPUT_NODE -> inputMasks;
                case RECURSIVE_EXTEND_OUTPUT_NODE -> outputMasks;
                case RECURSIVE_EXTEND_PATH_NODE -> pathMasks;
                case SCAN_NODE, EXTEND_NBR_NODE, GDS_GRAPH_NODE -> masks;
              };
          for (int target : SemiMaskTargets.resolve(plan, id)) {
            destination.merge(
                target,
                keys,
                (previous, next) -> {
                  Set<Object> both = new HashSet<>(previous);
                  both.retainAll(next);
                  return both;
                });
          }
          return null;
        }
        Map<String, Object> row = input.next();
        keys.add(row.get(masker.key().uniqueName()));
        return row;
      }
    };
  }

  /**
   * A chosen primary-key scan emits only the matching row; its index probe reads no value. The mask
   * is read at the first pull, after the maskers it depends on ran.
   */
  private Iterator<Map<String, Object>> scan(int id, ScanNodeTable scan) {
    Object key =
        scan.primaryKeyScan().map(pk -> RowValues.evaluate(pk.value(), Map.of())).orElse(null);
    return new Pull() {
      private Set<Object> mask;
      private int table = -1;
      private int offset;

      @Override
      Map<String, Object> compute() {
        if (table < 0) {
          mask = masks.get(id);
          table = 0;
        }
        while (table < scan.tableIds().size()) {
          long tableId = scan.tableIds().get(table);
          List<Map<String, Object>> tableRows = graph.rows(tableId);
          while (offset < tableRows.size()) {
            int current = offset++;
            InternalId nodeId = new InternalId(tableId, current);
            if (mask != null && !mask.contains(nodeId)) {
              continue;
            }
            if (scan.primaryKeyScan().isPresent()
                && !key.equals(
                    tableRows.get(current).get(scan.primaryKeyScan().get().key().propertyName()))) {
              continue;
            }
            Map<String, Object> row = new HashMap<>();
            row.put(scan.node().internalId().uniqueName(), nodeId);
            for (PropertyExpression property : scan.properties()) {
              row.put(property.uniqueName(), tableRows.get(current).get(property.propertyName()));
            }
            propertyValuesRead += scan.properties().size();
            return row;
          }
          table++;
          offset = 0;
        }
        return null;
      }
    };
  }

  /** One input row at a time: the key node's properties joined in, a key of another table drops. */
  private Iterator<Map<String, Object>> lookup(int id, QueryPrimaryKeyLookup lookup) {
    Iterator<Map<String, Object>> input = pull(childId(id, 0));
    return new Pull() {
      @Override
      Map<String, Object> compute() {
        while (input.hasNext()) {
          Map<String, Object> row = new HashMap<>(input.next());
          if (!(row.get(lookup.key().uniqueName()) instanceof InternalId key)
              || key.tableId() != lookup.tableId()
              || key.offset() >= graph.rows(lookup.tableId()).size()) {
            continue;
          }
          Map<String, Object> values = graph.rows(lookup.tableId()).get((int) key.offset());
          for (PropertyExpression property : lookup.properties()) {
            row.put(property.uniqueName(), values.get(property.propertyName()));
          }
          propertyValuesRead += lookup.properties().size();
          return row;
        }
        return null;
      }
    };
  }

  /** One input row at a time; each emitted neighbour counts as one expanded edge. */
  private Iterator<Map<String, Object>> extend(int id, Extend extend) {
    Iterator<Map<String, Object>> input = pull(childId(id, 0));
    String boundKey = extend.boundNode().internalId().uniqueName();
    String nbrKey = extend.nbrNode().internalId().uniqueName();
    boolean forward = extend.direction() != ExtendDirection.BWD;
    boolean backward = extend.direction() != ExtendDirection.FWD;
    List<Edge> edges = new ArrayList<>();
    for (CatalogEntry entry : extend.rel().entries()) {
      edges.addAll(graph.edges(entry.oid().value()));
    }
    return new Pull() {
      private Set<Object> mask;
      private boolean started;
      private Map<String, Object> row;
      private int edge;
      private boolean backwardPass;

      @Override
      Map<String, Object> compute() {
        if (!started) {
          mask = masks.get(id);
          started = true;
        }
        while (true) {
          if (row == null) {
            if (!input.hasNext()) {
              return null;
            }
            row = input.next();
            edge = 0;
            backwardPass = false;
          }
          Object bound = row.get(boundKey);
          while (edge < edges.size()) {
            Edge candidate = edges.get(edge);
            boolean useBackward = backwardPass;
            if (!useBackward) {
              backwardPass = backward;
              if (!backwardPass) {
                edge++;
              }
              if (forward
                  && candidate.src().equals(bound)
                  && (mask == null || mask.contains(candidate.dst()))) {
                return emit(row, candidate.dst(), candidate);
              }
            } else {
              backwardPass = false;
              edge++;
              if (candidate.dst().equals(bound)
                  && (mask == null || mask.contains(candidate.src()))) {
                return emit(row, candidate.src(), candidate);
              }
            }
          }
          row = null;
        }
      }

      private Map<String, Object> emit(Map<String, Object> input, InternalId nbr, Edge edge) {
        edgesExpanded++;
        propertyValuesRead += extend.properties().size();
        return extended(input, nbrKey, nbr, extend, edge);
      }
    };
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

  /**
   * The independent reference for native {@code LogicalRecursiveExtend}: a plain DFS over the
   * in-memory edge lists that applies bounds, direction, path semantic, the relationship predicate,
   * the input/output node masks and the intermediate-node mask, and emits one row per path as
   * {@code (bound ID, neighbour ID, length)}. It shares no code with the runtime.
   */
  private Iterator<Map<String, Object>> recursiveExtend(int id, RecursiveExtend extend) {
    if (extend.nodePredicateChild().isPresent()) {
      // The path-node mask is a build dependency of the extend: run it to completion first.
      drain(pull(childId(id, 0)));
    }
    if (extend.rel().entries().isEmpty()) {
      // The binder emptied the pattern (a false comprehension conjunct): native's recursive
      // extend plans no step and emits no row, not even the zero-length one.
      return List.<Map<String, Object>>of().iterator();
    }
    RecursiveInfo info = extend.recursive();
    Set<Object> inputMask = inputMasks.get(id);
    Set<Object> outputMask = outputMasks.get(id);
    Set<Object> pathMask = pathMasks.get(id);
    List<Edge> edges = new ArrayList<>();
    for (CatalogEntry entry : extend.rel().entries()) {
      edges.addAll(graph.edges(entry.oid().value()));
    }
    List<Map<String, Object>> out = new ArrayList<>();
    long cap = extend.limit().orElse(Long.MAX_VALUE);
    String boundKey = extend.boundNode().internalId().uniqueName();
    String nbrKey = extend.nbrNode().internalId().uniqueName();
    String lengthKey = info.length().uniqueName();
    boolean forward = extend.direction() != ExtendDirection.BWD;
    boolean backward = extend.direction() != ExtendDirection.FWD;
    for (CatalogEntry entry : extend.boundNode().entries()) {
      long tableId = entry.oid().value();
      List<Map<String, Object>> rows = graph.rows(tableId);
      for (int offset = 0; offset < rows.size(); offset++) {
        InternalId source = new InternalId(tableId, offset);
        if (inputMask != null && !inputMask.contains(source)) {
          continue;
        }
        List<InternalId> nodes = new ArrayList<>();
        List<InternalId> pathEdges = new ArrayList<>();
        nodes.add(source);
        dfs(extend, edges, out, nodes, pathEdges, outputMask, pathMask, cap, forward, backward);
        if (out.size() >= cap) {
          return out.iterator();
        }
      }
    }
    return out.iterator();
  }

  private void dfs(
      RecursiveExtend extend,
      List<Edge> edges,
      List<Map<String, Object>> out,
      List<InternalId> nodes,
      List<InternalId> pathEdges,
      Set<Object> outputMask,
      Set<Object> pathMask,
      long cap,
      boolean forward,
      boolean backward) {
    if (out.size() >= cap) {
      return;
    }
    RecursiveInfo info = extend.recursive();
    int depth = nodes.size() - 1;
    if (depth >= info.lowerBound()) {
      emit(extend, out, nodes, outputMask, pathMask);
      if (out.size() >= cap) {
        return;
      }
    }
    if (depth >= info.upperBound()) {
      return;
    }
    InternalId current = nodes.get(depth);
    for (Edge edge : edges) {
      if (forward && edge.src().equals(current)) {
        visit(
            extend,
            edges,
            out,
            nodes,
            pathEdges,
            outputMask,
            pathMask,
            cap,
            forward,
            backward,
            edge,
            edge.dst());
        if (out.size() >= cap) {
          return;
        }
      }
      if (backward && edge.dst().equals(current)) {
        visit(
            extend,
            edges,
            out,
            nodes,
            pathEdges,
            outputMask,
            pathMask,
            cap,
            forward,
            backward,
            edge,
            edge.src());
        if (out.size() >= cap) {
          return;
        }
      }
    }
  }

  private void visit(
      RecursiveExtend extend,
      List<Edge> edges,
      List<Map<String, Object>> out,
      List<InternalId> nodes,
      List<InternalId> pathEdges,
      Set<Object> outputMask,
      Set<Object> pathMask,
      long cap,
      boolean forward,
      boolean backward,
      Edge edge,
      InternalId next) {
    RecursiveInfo info = extend.recursive();
    if (info.semantic() == PathSemantic.TRAIL && pathEdges.contains(edge.id())) {
      return;
    }
    // GQL ACYCLIC: no node repeats, the source and the destination included.
    if (info.semantic() == PathSemantic.ACYCLIC && nodes.contains(next)) {
      return;
    }
    if (info.relPredicate().isPresent()
        && !RowValues.keeps(
            RowValues.evaluate(
                info.relPredicate().get(), edgeRow(extend, edge, info.relPredicate().get())))) {
      return;
    }
    nodes.add(next);
    pathEdges.add(edge.id());
    dfs(extend, edges, out, nodes, pathEdges, outputMask, pathMask, cap, forward, backward);
    pathEdges.removeLast();
    nodes.removeLast();
  }

  private static Map<String, Object> edgeRow(
      RecursiveExtend extend, Edge edge, BoundExpression predicate) {
    Map<String, Object> row = new HashMap<>();
    row.put(extend.rel().internalId().uniqueName(), edge.id());
    collectEdgeProperties(extend, edge, predicate, row);
    return row;
  }

  private static void collectEdgeProperties(
      RecursiveExtend extend, Edge edge, BoundExpression expression, Map<String, Object> row) {
    if (expression instanceof PropertyExpression property
        && property.variableUniqueName().equals(extend.rel().uniqueName())) {
      row.put(property.uniqueName(), edge.properties().get(property.propertyName()));
      return;
    }
    for (BoundExpression child : expression.children()) {
      collectEdgeProperties(extend, edge, child, row);
    }
  }

  private static void emit(
      RecursiveExtend extend,
      List<Map<String, Object>> out,
      List<InternalId> nodes,
      Set<Object> outputMask,
      Set<Object> pathMask) {
    InternalId nbr = nodes.getLast();
    // Native restricts a destination to the neighbour node's tables before the output mask and
    // the path-node mask are checked.
    if (!neighbourTable(extend, nbr)) {
      return;
    }
    if (outputMask != null && !outputMask.contains(nbr)) {
      return;
    }
    if (pathMask != null) {
      for (int i = 1; i < nodes.size() - 1; i++) {
        if (!pathMask.contains(nodes.get(i))) {
          return;
        }
      }
    }
    Map<String, Object> row = new HashMap<>();
    row.put(extend.boundNode().internalId().uniqueName(), nodes.getFirst());
    row.put(extend.nbrNode().internalId().uniqueName(), nbr);
    row.put(extend.recursive().length().uniqueName(), (long) (nodes.size() - 1));
    out.add(row);
  }

  /** Whether {@code nbr}'s table is one of the recursive extend's neighbour node tables. */
  private static boolean neighbourTable(RecursiveExtend extend, InternalId nbr) {
    for (CatalogEntry entry : extend.nbrNode().entries()) {
      if (entry.oid().value() == nbr.tableId()) {
        return true;
      }
    }
    return false;
  }

  /**
   * The side holding the semi maskers runs first, as native dependency order requires. The build
   * side is materialized at the first pull; probe rows then stream through it.
   */
  /**
   * The accumulate's input rows, materialized at the first read. An {@code OPTIONAL_} accumulate
   * over no row yields one row of nulls.
   */
  private List<Map<String, Object>> accumulatedRows(int id) {
    List<Map<String, Object>> rows = accumulated.get(id);
    if (rows == null) {
      rows = drain(pull(childId(id, 0)));
      Accumulate accumulate = (Accumulate) plan.operator(id);
      if (rows.isEmpty() && accumulate.accumulateType() == AccumulateType.OPTIONAL_) {
        rows = List.of(nullRow(accumulate.schema().expressionsInScope()));
      }
      accumulated.put(id, rows);
    }
    return rows;
  }

  /** The linked accumulate's rows, reduced to the scan's expressions. */
  private Iterator<Map<String, Object>> expressionsScan(ExpressionsScan scan) {
    Accumulate accumulate = CorrelatedScans.link(plan.root()).get(scan);
    int accumulateId = -1;
    List<LogicalOperator> operators = plan.operators();
    for (int i = 0; i < operators.size(); i++) {
      if (operators.get(i) == accumulate) {
        accumulateId = i;
      }
    }
    List<Map<String, Object>> result = new ArrayList<>();
    for (Map<String, Object> row : accumulatedRows(accumulateId)) {
      Map<String, Object> projected = new HashMap<>();
      for (BoundExpression expression : scan.expressions()) {
        projected.put(expression.uniqueName(), row.get(expression.uniqueName()));
      }
      result.add(projected);
    }
    return result.iterator();
  }

  private static Map<String, Object> nullRow(List<BoundExpression> expressions) {
    Map<String, Object> row = new HashMap<>();
    for (BoundExpression expression : expressions) {
      row.put(expression.uniqueName(), null);
    }
    return row;
  }

  /**
   * A join on every condition. Null keys match nothing. A left join null-extends a probe row
   * without a match by the build side's other expressions. A mark join emits every probe row once
   * with its mark, true when the key has a match. A count join emits every probe row once with its
   * build row's count, or zero for its count columns when the key has no match.
   */
  private Iterator<Map<String, Object>> hashJoin(int id, HashJoin join) {
    boolean left = join.joinType() == JoinType.LEFT;
    boolean mark = join.joinType() == JoinType.MARK;
    boolean count = join.joinType() == JoinType.COUNT;
    List<JoinCondition> conditions = join.conditions();
    boolean probeFirst = join.sipInfo().position() == SemiMaskPosition.ON_PROBE;
    return new Pull() {
      private Iterator<Map<String, Object>> probe;
      private Map<List<Object>, List<Map<String, Object>>> table;
      private Map<String, Object> outer;
      private List<Map<String, Object>> matches = List.of();
      private int next;

      @Override
      Map<String, Object> compute() {
        if (table == null) {
          if (probeFirst) {
            probe = drain(pull(childId(id, 0))).iterator();
          }
          table = new HashMap<>();
          for (Map<String, Object> row : drain(pull(childId(id, 1)))) {
            List<Object> key = conditionKeys(row, conditions, false);
            if (!key.contains(null)) {
              table.computeIfAbsent(key, ignored -> new ArrayList<>()).add(row);
            }
          }
          if (!probeFirst) {
            probe = pull(childId(id, 0));
          }
        }
        while (next == matches.size()) {
          if (!probe.hasNext()) {
            return null;
          }
          outer = probe.next();
          List<Object> key = conditionKeys(outer, conditions, true);
          matches = key.contains(null) ? List.of() : table.getOrDefault(key, List.of());
          next = 0;
          if (mark) {
            Map<String, Object> row = new HashMap<>(outer);
            row.put(join.mark().uniqueName(), !matches.isEmpty());
            matches = List.of();
            return row;
          }
          if (count && matches.isEmpty()) {
            Map<String, Object> row = new HashMap<>(outer);
            for (BoundExpression expression : join.build().schema().expressionsInScope()) {
              row.putIfAbsent(
                  expression.uniqueName(),
                  expression instanceof BoundExpression.AggregateFunctionExpression ? 0L : null);
            }
            return row;
          }
          if (matches.isEmpty() && left) {
            Map<String, Object> row = new HashMap<>(outer);
            for (BoundExpression expression : join.build().schema().expressionsInScope()) {
              row.putIfAbsent(expression.uniqueName(), null);
            }
            return row;
          }
        }
        Map<String, Object> row = new HashMap<>(outer);
        row.putAll(matches.get(next++));
        return row;
      }
    };
  }

  /** Materialized at the first pull, in native dependency order. */
  private Iterator<Map<String, Object>> intersect(int id, Intersect intersect) {
    return new Pull() {
      private Iterator<Map<String, Object>> rows;

      @Override
      Map<String, Object> compute() {
        if (rows == null) {
          rows = intersectRows(id, intersect).iterator();
        }
        return rows.hasNext() ? rows.next() : null;
      }
    };
  }

  private List<Map<String, Object>> intersectRows(int id, Intersect intersect) {
    boolean probeFirst = intersect.sipInfo().position() == SemiMaskPosition.ON_PROBE;
    List<Map<String, Object>> probeRows = probeFirst ? drain(pull(childId(id, 0))) : null;
    List<Map<List<Object>, Map<Object, List<Map<String, Object>>>>> builds = new ArrayList<>();
    for (int i = 0; i < intersect.builds().size(); i++) {
      Map<List<Object>, Map<Object, List<Map<String, Object>>>> byKey = new HashMap<>();
      for (Map<String, Object> row : drain(pull(childId(id, i + 1)))) {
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
      probeRows = drain(pull(childId(id, 0)));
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

  /** The number of edges of the counted inner tables, read as metadata: no edge is expanded. */
  private Map<String, Object> countRelTable(CountRelTable count) {
    long edges = 0;
    for (CatalogEntry group : graph.catalog.relGroups()) {
      CatalogEntry.RelGroupPayload payload = (CatalogEntry.RelGroupPayload) group.payload();
      for (CatalogEntry.RelTableInfo info : payload.relTableInfos()) {
        if (!count.relTableIds().contains(info.relTableOid())) {
          continue;
        }
        for (Edge edge : graph.edges(group.oid().value())) {
          if (edge.src().tableId() == info.srcTableId()
              && edge.dst().tableId() == info.dstTableId()) {
            edges++;
          }
        }
      }
    }
    Map<String, Object> row = new HashMap<>();
    row.put(count.countExpression().uniqueName(), edges);
    return row;
  }

  private static Map<String, Object> countRow(BoundExpression count, long value) {
    Map<String, Object> row = new HashMap<>();
    row.put(count.uniqueName(), value);
    return row;
  }

  /**
   * The walks along {@code hops}, counted forward from every node of the first from-table (or only
   * from {@code start} when given), the reverse of the operator's backward propagation.
   */
  private long pathsFrom(List<CountChainHop> hops, InternalId start) {
    Map<InternalId, Long> counts = new HashMap<>();
    if (start != null) {
      counts.put(start, 1L);
    } else {
      long from = hops.getFirst().fromTableId();
      for (int offset = 0; offset < graph.rows(from).size(); offset++) {
        counts.put(new InternalId(from, offset), 1L);
      }
    }
    for (CountChainHop hop : hops) {
      Map<InternalId, Long> next = new HashMap<>();
      for (Map.Entry<InternalId, Long> entry : counts.entrySet()) {
        for (InternalId to : hopTargets(hop, entry.getKey())) {
          next.merge(to, entry.getValue(), Long::sum);
        }
      }
      counts = next;
    }
    long total = 0;
    for (long count : counts.values()) {
      total += count;
    }
    return total;
  }

  /**
   * A tree of hops by enumeration: the embeddings below node {@code at} bound to {@code id} are the
   * product, over the hops leaving {@code at}, of the embeddings summed over each hop's targets (at
   * least one for an optional hop).
   */
  private long treeCount(CountExtendChain chain) {
    long root = chain.hops().getFirst().fromTableId();
    long total = 0;
    for (int offset = 0; offset < graph.rows(root).size(); offset++) {
      total = Math.addExact(total, embeddingsBelow(chain, 0, new InternalId(root, offset)));
    }
    return total;
  }

  private long embeddingsBelow(CountExtendChain chain, int at, InternalId id) {
    long product = 1;
    for (int k = 0; k < chain.hops().size(); k++) {
      if (chain.fromNodes().get(k) != at) {
        continue;
      }
      long sum = 0;
      for (InternalId target : hopTargets(chain.hops().get(k), id)) {
        sum = Math.addExact(sum, embeddingsBelow(chain, k + 1, target));
      }
      product = Math.multiplyExact(product, chain.optional().get(k) ? Math.max(sum, 1) : sum);
    }
    return product;
  }

  /** The rows of {@code hop} read from {@code from}, one target per row, multi-edges repeated. */
  private List<InternalId> hopTargets(CountChainHop hop, InternalId from) {
    List<InternalId> targets = new ArrayList<>();
    for (CatalogEntry group : graph.catalog.relGroups()) {
      CatalogEntry.RelGroupPayload payload = (CatalogEntry.RelGroupPayload) group.payload();
      for (CatalogEntry.RelTableInfo info : payload.relTableInfos()) {
        if (info.relTableOid() != hop.relTableId()) {
          continue;
        }
        for (Edge edge : graph.edges(group.oid().value())) {
          if (edge.src().tableId() != info.srcTableId()
              || edge.dst().tableId() != info.dstTableId()) {
            continue;
          }
          if (hop.direction() == ExtendDirection.FWD && edge.src().equals(from)) {
            targets.add(edge.dst());
          } else if (hop.direction() == ExtendDirection.BWD && edge.dst().equals(from)) {
            targets.add(edge.src());
          }
        }
      }
    }
    return targets;
  }

  /**
   * The anti-edge chain by enumeration: every prefix tuple {@code (n0, n1, n2)} with {@code n0 !=
   * n2} and no negated edge between them, times the suffix walks from {@code n2}.
   */
  private long antiEdgeChain(CountAntiEdgeChain chain) {
    CountChainHop forward =
        new CountChainHop(
            chain.antiRelTableId(),
            chain.antiRelName(),
            ExtendDirection.FWD,
            chain.midTableId(),
            chain.midTableId());
    CountChainHop backward =
        new CountChainHop(
            chain.antiRelTableId(),
            chain.antiRelName(),
            ExtendDirection.BWD,
            chain.midTableId(),
            chain.midTableId());
    long total = 0;
    for (int offset = 0; offset < graph.rows(chain.midTableId()).size(); offset++) {
      InternalId n1 = new InternalId(chain.midTableId(), offset);
      for (InternalId n0 : directed(chain.n0Direction(), forward, backward, n1)) {
        for (InternalId n2 : directed(chain.n2Direction(), forward, backward, n1)) {
          if (n0.equals(n2)
              || directed(chain.antiDirection(), forward, backward, n0).contains(n2)) {
            continue;
          }
          total += pathsFrom(chain.suffixHops(), n2);
        }
      }
    }
    return total;
  }

  private List<InternalId> directed(
      ExtendDirection direction, CountChainHop forward, CountChainHop backward, InternalId from) {
    List<InternalId> targets = new ArrayList<>();
    if (direction != ExtendDirection.BWD) {
      targets.addAll(hopTargets(forward, from));
    }
    if (direction != ExtendDirection.FWD) {
      targets.addAll(hopTargets(backward, from));
    }
    return targets;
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
        row.put(function.uniqueName(), aggregateValue(function, group.getValue()));
      }
      out.add(row);
    }
    return out;
  }

  /**
   * Counts as {@link #count}; a non-distinct {@code SUM} over integers adds its valid inputs (null
   * for none), and {@code MIN} and {@code MAX} keep the least and the greatest valid input, as the
   * merge aggregates of a regrouped aggregate need.
   */
  private static Object aggregateValue(
      AggregateFunctionExpression aggregate, List<Map<String, Object>> rows) {
    AggregateKind kind = AggregateKind.of(aggregate.overload());
    if (kind == AggregateKind.COUNT_STAR || kind == AggregateKind.COUNT) {
      return count(aggregate, rows);
    }
    if (aggregate.distinct() || kind == AggregateKind.AVG) {
      throw new AssertionError("the interpreter does not evaluate " + aggregate);
    }
    BoundExpression input = aggregate.children().getFirst();
    Object result = null;
    for (Map<String, Object> row : rows) {
      Object value = RowValues.evaluate(input, row);
      if (value == null) {
        continue;
      }
      if (result == null) {
        result = value;
      } else if (kind == AggregateKind.SUM) {
        result = Math.addExact((Long) result, (Long) value);
      } else if (kind == AggregateKind.MIN
          ? compare(value, result) < 0
          : compare(value, result) > 0) {
        result = value;
      }
    }
    return result;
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

  private static List<Object> conditionKeys(
      Map<String, Object> row, List<JoinCondition> conditions, boolean probe) {
    List<Object> result = new ArrayList<>();
    for (JoinCondition condition : conditions) {
      BoundExpression key = probe ? condition.probeKey() : condition.buildKey();
      result.add(RowValues.evaluate(key, row));
    }
    return result;
  }

  private static List<Object> keys(Map<String, Object> row, List<PropertyExpression> keys) {
    List<Object> result = new ArrayList<>();
    for (PropertyExpression key : keys) {
      result.add(row.get(key.uniqueName()));
    }
    return result;
  }

  /**
   * Order by the keys with native null placement: a null is greater than every value, so it is last
   * for an ascending key and first for a descending one. Equal keys keep their input order (stable
   * sort).
   */
  static Comparator<Map<String, Object>> order(
      List<BoundExpression> keys, List<Boolean> ascending) {
    return (left, right) -> {
      for (int i = 0; i < keys.size(); i++) {
        Object a = left.get(keys.get(i).uniqueName());
        Object b = right.get(keys.get(i).uniqueName());
        int order = compare(a, b);
        if (order != 0) {
          return ascending.get(i) ? order : -order;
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
      case RowReferenceEvaluator.Date d ->
          Integer.compare(d.days(), ((RowReferenceEvaluator.Date) b).days());
      case RowReferenceEvaluator.Str s ->
          ScalarFunctions.compareBytes(
              MemorySegment.ofArray(s.bytes()),
              s.bytes().length,
              MemorySegment.ofArray(((RowReferenceEvaluator.Str) b).bytes()),
              ((RowReferenceEvaluator.Str) b).bytes().length);
      default -> throw new AssertionError("unordered value " + a);
    };
  }
}
