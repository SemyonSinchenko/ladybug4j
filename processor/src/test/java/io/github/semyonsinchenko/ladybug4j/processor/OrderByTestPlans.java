package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.function.row.ValueForm;
import io.github.semyonsinchenko.ladybug4j.processor.AggregateTestPlans.Source;
import io.github.semyonsinchenko.ladybug4j.processor.sort.OrderByScan;
import io.github.semyonsinchenko.ladybug4j.processor.sort.OrderBySink;
import io.github.semyonsinchenko.ladybug4j.processor.sort.OrderKeys;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Test-only order-by plans: {@code source (0) -> OrderBySink (1)} then {@code OrderByScan (2) ->
 * root collector (3)} over an {@link AggregateTestPlans.Source}, with every source column a
 * payload, shaped as the mapper shapes it: one stored row per selected tuple without unflat groups
 * or with a single unflat chunk, else the flat chunks' columns one row per batch and each unflat
 * chunk a factorized group. An executor returns the rendered rows in result order.
 */
final class OrderByTestPlans {

  /** Operator IDs: the sink and the scan. */
  static final int SINK = 1;

  static final int SCAN = 2;

  private OrderByTestPlans() {}

  /** One order key: a source column and its direction. */
  record Key(int chunk, int slot, boolean descending) {
    static Key asc(int chunk, int slot) {
      return new Key(chunk, slot, false);
    }

    static Key desc(int chunk, int slot) {
      return new Key(chunk, slot, true);
    }
  }

  /** A full sort without a window. */
  static PhysicalPlan sort(Source source, Key... keys) {
    return plan(source, List.of(keys), 0, -1, false);
  }

  /** A top-k with {@code skip} and {@code limit}. */
  static PhysicalPlan topK(Source source, long skip, long limit, Key... keys) {
    return plan(source, List.of(keys), skip, limit, true);
  }

  /** A full sort whose scan applies the window, as the mapper builds an overflowing top-k. */
  static PhysicalPlan windowed(Source source, long skip, long limit, Key... keys) {
    return plan(source, List.of(keys), skip, limit, false);
  }

  /**
   * The plan: a top-k sink and scan when {@code topK}, else a full sort whose scan applies {@code
   * skip} and {@code limit} (-1 for none).
   */
  static PhysicalPlan plan(Source source, List<Key> keys, long skip, long limit, boolean topK) {
    return plan(source, keys, skip, limit, topK, JoinTestPlans.collector());
  }

  /** {@link #plan(Source, List, long, long, boolean)} with the operator {@code top} creates. */
  static PhysicalPlan plan(
      Source source,
      List<Key> keys,
      long skip,
      long limit,
      boolean topK,
      JoinTestPlans.TopFactory top) {
    List<AggregateTestPlans.ChunkSpec> chunks = source.chunks;
    List<Integer> flat = new ArrayList<>();
    List<Integer> unflat = new ArrayList<>();
    for (int c = 0; c < chunks.size(); c++) {
      (chunks.get(c).flat() ? flat : unflat).add(c);
    }
    boolean factorized = !unflat.isEmpty() && (!flat.isEmpty() || unflat.size() > 1);
    List<Integer> flatPart = factorized ? flat : allChunks(chunks.size());
    List<DataPos> payloads = new ArrayList<>();
    List<VectorLayout> payloadLayouts = new ArrayList<>();
    List<LogicalTypeId> flatTypes = new ArrayList<>();
    for (int c : flatPart) {
      List<LogicalTypeId> types = chunks.get(c).types();
      for (int v = 0; v < types.size(); v++) {
        payloads.add(new DataPos(c, v));
        payloadLayouts.add(VectorLayouts.of(types.get(v)));
        flatTypes.add(types.get(v));
      }
    }
    List<List<DataPos>> lists = new ArrayList<>();
    List<List<VectorLayout>> listLayouts = new ArrayList<>();
    if (factorized) {
      for (int c : unflat) {
        List<DataPos> positions = new ArrayList<>();
        List<VectorLayout> layouts = new ArrayList<>();
        List<LogicalTypeId> types = chunks.get(c).types();
        for (int v = 0; v < types.size(); v++) {
          positions.add(new DataPos(c, v));
          layouts.add(VectorLayouts.of(types.get(v)));
        }
        lists.add(positions);
        listLayouts.add(layouts);
      }
    }
    int rowChunk = !factorized && !unflat.isEmpty() ? unflat.getFirst() : -1;
    List<ValueForm> kinds = new ArrayList<>();
    List<Boolean> descending = new ArrayList<>();
    List<Boolean> floating = new ArrayList<>();
    List<Boolean> interval = new ArrayList<>();
    List<DataPos> keyPositions = new ArrayList<>();
    int[] keyColumns = new int[keys.size()];
    for (int k = 0; k < keys.size(); k++) {
      Key key = keys.get(k);
      DataPos position = new DataPos(key.chunk(), key.slot());
      LogicalTypeId keyType = chunks.get(key.chunk()).types().get(key.slot());
      kinds.add(OrderKeys.formOf(keyType));
      floating.add(OrderKeys.floatingKey(keyType));
      interval.add(OrderKeys.intervalKey(keyType));
      descending.add(key.descending());
      keyPositions.add(position);
      keyColumns[k] = payloads.indexOf(position);
      if (keyColumns[k] < 0) {
        throw new IllegalArgumentException("key " + key + " is not in the flat part");
      }
    }
    int[] inputScope = allChunks(chunks.size()).stream().mapToInt(Integer::intValue).toArray();
    OrderBySink sink =
        new OrderBySink(
            SINK,
            topK ? PhysicalOperatorType.TOP_K : PhysicalOperatorType.ORDER_BY,
            source,
            "keys",
            "payloads",
            new OrderKeys(
                kinds,
                descending,
                Collections.nCopies(kinds.size(), false),
                floating,
                interval,
                keyColumns),
            keyPositions,
            new OrderBySink.Columns(payloads, payloadLayouts, lists, listLayouts, rowChunk),
            inputScope,
            topK ? skip : 0,
            topK ? limit : -1,
            false);
    int[] listChunks = new int[lists.size()];
    for (int g = 0; g < listChunks.length; g++) {
      listChunks[g] = g + 1;
    }
    int[] outputScope = new int[1 + lists.size()];
    for (int c = 0; c < outputScope.length; c++) {
      outputScope[c] = c;
    }
    OrderByScan scan =
        new OrderByScan(
            SCAN,
            topK ? PhysicalOperatorType.TOP_K_SCAN : PhysicalOperatorType.ORDER_BY_SCAN,
            sink,
            0,
            listChunks,
            skip,
            limit < 0 ? Long.MAX_VALUE : limit,
            outputScope);
    List<ResultSetDescriptor.ChunkDescriptor> output = new ArrayList<>();
    output.add(
        new ResultSetDescriptor.ChunkDescriptor(
            factorized, false, names(flatTypes.size()), flatTypes, false));
    List<LogicalTypeId> outputTypes = new ArrayList<>(flatTypes);
    List<DataPos> outputs = new ArrayList<>();
    for (int i = 0; i < flatTypes.size(); i++) {
      outputs.add(new DataPos(0, i));
    }
    if (factorized) {
      for (int g = 0; g < unflat.size(); g++) {
        List<LogicalTypeId> types = chunks.get(unflat.get(g)).types();
        output.add(
            new ResultSetDescriptor.ChunkDescriptor(
                false, false, names(types.size()), types, false));
        for (int v = 0; v < types.size(); v++) {
          outputTypes.add(types.get(v));
          outputs.add(new DataPos(g + 1, v));
        }
      }
    }
    ResultSetDescriptor outputDescriptor = new ResultSetDescriptor(output);
    PhysicalOperator collector = top.create(scan, 3, outputTypes, outputs, outputDescriptor);
    return JoinTestPlans.twoPipelines(
        List.of(source, sink), source.descriptor(), List.of(scan, collector), outputDescriptor);
  }

  private static List<Integer> allChunks(int count) {
    List<Integer> all = new ArrayList<>();
    for (int c = 0; c < count; c++) {
      all.add(c);
    }
    return all;
  }

  private static List<String> names(int count) {
    List<String> names = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      names.add("o" + i);
    }
    return names;
  }

  /** The rendered rows of one execution in result order, and its profile. */
  record Outcome(List<String> rows, QueryProfile profile) {}

  /**
   * Executes {@code plan}, renders every row as {@code v0|v1|...} in result order, and checks that
   * every native byte, owner, and scope below the query returned.
   */
  static Outcome run(PhysicalPlan plan, ExecutionOptions options, MemoryGovernor governor) {
    long baseline = governor.outstandingBytes();
    long owners = governor.metrics().snapshot().ownersOutstanding();
    MemoryScope scope = MemoryScope.create("order-by-test", ScopeRole.QUERY);
    ExecutionContext context = TestPlans.context(governor, scope, options);
    List<String> rows = new ArrayList<>();
    try (TaskScheduler scheduler = TaskScheduler.create(options.maxThreads())) {
      ResultBatches.Drained table;
      try {
        table = ResultBatches.execute(scheduler, plan, context);
        JoinTestPlans.assertScopesReleased(scope);
      } finally {
        scope.close();
      }
      try (table) {
        for (long row = 0; row < table.rowCount(); row++) {
          List<String> values = new ArrayList<>();
          for (int column = 0; column < table.columnCount(); column++) {
            values.add(AggregateTestPlans.render(table, row, column));
          }
          rows.add(String.join("|", values));
        }
      }
    }
    if (governor.outstandingBytes() != baseline
        || governor.metrics().snapshot().ownersOutstanding() != owners) {
      throw new AssertionError(
          "native bytes or owners did not return to the baseline: "
              + governor.outstandingBytes()
              + " != "
              + baseline);
    }
    return new Outcome(rows, context.profile());
  }
}
