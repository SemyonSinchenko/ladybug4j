package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionWriter;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashJoinBuild;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashJoinProbe;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTable;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultCollector;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Test-only plans around the hash join: a scripted internal-ID source, the two-pipeline plans of a
 * single-key join (unflat or flattened probe key, flat payloads), a two-key join, and a join whose
 * build side carries a list payload group, plus an executor returning rendered rows.
 *
 * <p>A {@code null} row of an ID script is a null key. Operators of this stage never produce a null
 * internal ID, so a script with null rows writes into {@link #NULLABLE_ID} vectors to drive the
 * join's null-key paths.
 */
final class JoinTestPlans {

  static final VectorLayout INT64 = VectorLayout.fixedWidth(8, true);
  static final VectorLayout STRING = VectorLayout.utf8(true);
  static final VectorLayout ID = VectorLayout.internalId();
  static final VectorLayout NULLABLE_ID = VectorLayout.internalId(true);

  private JoinTestPlans() {}

  /** A row of an ID script: table ID and offset. */
  static long[] id(long tableId, long offset) {
    return new long[] {tableId, offset};
  }

  /**
   * Emits scripted batches of internal IDs, one batch per pull through a shared counter, so several
   * workers split them; after the script it repeats it until {@code total} batches were emitted.
   * Batch {@code b} writes {@code script[b][row]} into chunk 0 slot 0 under the configured
   * selection form (ALL, INDEXED every second row, BITMASK every third row) and, when {@code
   * second} is set, {@code second[b][row]} into chunk 1 slot 0 under ALL. With payloads, chunk 0
   * slot 1 holds {@code offset * 10 + tableId} and slot 2 the string {@code v<tableId>:<offset>}
   * (zero and the empty string for a null key). Labels are encoded once, so a batch allocates no
   * heap object per row.
   */
  static final class IdSource implements PhysicalOperator {
    final int id;
    final long[][][] script;
    final long[][][] second;
    final SelectionForm form;
    final boolean payloads;
    final int total;
    private final VectorLayout idLayout;
    private final MemorySegment[] labelBytes;
    private final int[][] labelEnds;

    IdSource(
        int id,
        long[][][] script,
        long[][][] second,
        SelectionForm form,
        boolean payloads,
        int total) {
      this.id = id;
      this.script = script;
      this.second = second;
      this.form = form;
      this.payloads = payloads;
      this.total = total;
      this.idLayout = hasNull(script) || (second != null && hasNull(second)) ? NULLABLE_ID : ID;
      this.labelBytes = new MemorySegment[script.length];
      this.labelEnds = new int[script.length][];
      for (int b = 0; payloads && b < script.length; b++) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        labelEnds[b] = new int[script[b].length];
        for (int i = 0; i < script[b].length; i++) {
          bytes.writeBytes(script[b][i] == null ? new byte[0] : label(script[b][i]));
          labelEnds[b][i] = bytes.size();
        }
        labelBytes[b] = MemorySegment.ofArray(bytes.toByteArray());
      }
    }

    private static boolean hasNull(long[][][] batches) {
      for (long[][] batch : batches) {
        for (long[] row : batch) {
          if (row == null) {
            return true;
          }
        }
      }
      return false;
    }

    static IdSource of(int id, SelectionForm form, boolean payloads, long[][]... batches) {
      return new IdSource(id, batches, null, form, payloads, batches.length);
    }

    /** The positions of batch rows {@code [0, rows)} the selection form selects. */
    static boolean selected(SelectionForm form, int row) {
      return switch (form) {
        case ALL -> true;
        case INDEXED -> row % 2 == 0;
        case BITMASK -> row % 3 == 0;
      };
    }

    @Override
    public int id() {
      return id;
    }

    @Override
    public PhysicalOperatorType type() {
      return PhysicalOperatorType.TABLE_FUNCTION_CALL;
    }

    @Override
    public List<PhysicalOperator> children() {
      return List.of();
    }

    @Override
    public boolean isSource() {
      return true;
    }

    @Override
    public OperatorSharedState createSharedState(ExecutionContext context) {
      return new TestPlans.NumberSource.Counter();
    }

    @Override
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState child) {
      AtomicInteger next =
          ((TestPlans.NumberSource.Counter) worker.execution().sharedState(id)).next;
      DataChunk chunk = worker.chunk(0);
      ValueVector ids = install(worker, chunk, 0, idLayout);
      ValueVector numbers = payloads ? install(worker, chunk, 1, INT64) : null;
      ValueVector strings = payloads ? install(worker, chunk, 2, STRING) : null;
      DataChunk secondChunk = second != null ? worker.chunk(1) : null;
      ValueVector secondIds = second != null ? install(worker, secondChunk, 0, idLayout) : null;
      return new StreamingState(id, worker) {
        @Override
        public boolean next() {
          worker.checkCancelled(operatorId);
          int pull = next.getAndIncrement();
          if (pull >= total) {
            return false;
          }
          int batch = pull % script.length;
          long[][] rows = script[batch];
          chunk.reset(rows.length);
          VectorView view = ids.openWriteView(0, rows.length);
          writeIds(view, rows);
          if (payloads) {
            VectorView values = numbers.openWriteView(0, rows.length);
            for (int i = 0; i < rows.length; i++) {
              values.setLong(i, rows[i] == null ? 0 : rows[i][1] * 10 + rows[i][0]);
            }
            writeLabels(strings, batch, rows.length);
          }
          select(chunk, rows.length);
          if (second != null) {
            long[][] other = second[batch];
            secondChunk.reset(other.length);
            writeIds(secondIds.openWriteView(0, other.length), other);
          }
          return true;
        }
      };
    }

    static byte[] label(long[] row) {
      return ("v" + row[0] + ":" + row[1]).getBytes(StandardCharsets.UTF_8);
    }

    private void writeLabels(ValueVector strings, int batch, int rows) {
      MemorySegment bytes = labelBytes[batch];
      long cursor = strings.reserveUtf8(0, bytes.byteSize());
      VectorView view = strings.openWriteView(0, rows);
      MemorySegment.copy(bytes, 0, view.data(), cursor, bytes.byteSize());
      MemorySegment ends = view.offsets();
      for (int i = 0; i < rows; i++) {
        ends.set(
            NativeLayouts.LE_INT,
            (long) (view.base() + i + 1) << 2,
            (int) cursor + labelEnds[batch][i]);
      }
      strings.commitUtf8(0, rows);
    }

    private static void writeIds(VectorView view, long[][] rows) {
      for (int i = 0; i < rows.length; i++) {
        if (rows[i] == null) {
          view.setNull(i);
        } else {
          view.setId(i, rows[i][0], rows[i][1]);
        }
      }
    }

    private void select(DataChunk chunk, int rows) {
      SelectionWriter writer = chunk.selectionWriter();
      switch (form) {
        case ALL -> chunk.selectAll(rows);
        case INDEXED -> {
          MemorySegment positions = writer.beginIndexed(rows, (rows + 1) / 2);
          int count = 0;
          for (int i = 0; i < rows; i += 2) {
            positions.set(NativeLayouts.LE_INT, (long) count++ << 2, i);
          }
          writer.publishIndexed(count);
        }
        case BITMASK -> {
          MemorySegment words = writer.beginBitmask(rows);
          for (int i = 0; i < rows; i += 3) {
            long offset = (long) (i >>> 6) << 3;
            words.set(
                NativeLayouts.LE_LONG,
                offset,
                words.get(NativeLayouts.LE_LONG, offset) | (1L << (i & 63)));
          }
          writer.publishBitmask();
        }
      }
    }

    @Override
    public String describe() {
      return "ids";
    }
  }

  /** The logical types of the eight payload columns, in value-form order. */
  static final List<LogicalTypeId> ALL_PAYLOAD_TYPES =
      List.of(
          LogicalTypeId.INT8,
          LogicalTypeId.INT16,
          LogicalTypeId.INT32,
          LogicalTypeId.INT64,
          LogicalTypeId.INT128,
          LogicalTypeId.BOOL,
          LogicalTypeId.STRING,
          LogicalTypeId.INTERNAL_ID);

  /**
   * The nested payload columns an {@link AllPayloadIdSource} with nested payloads adds after the
   * eight scalar ones: a list, a struct, a node value, and a relationship value.
   */
  static final List<LogicalType> NESTED_PAYLOAD_TYPES =
      List.of(
          LogicalType.list(LogicalType.INT64),
          LogicalType.struct(
              List.of(
                  new LogicalType.StructField("a", LogicalType.INT64),
                  new LogicalType.StructField("b", LogicalType.STRING))),
          LogicalType.node(
              List.of(
                  new LogicalType.StructField("_ID", LogicalType.INTERNAL_ID),
                  new LogicalType.StructField("_LABEL", LogicalType.STRING),
                  new LogicalType.StructField("name", LogicalType.STRING))),
          LogicalType.rel(
              List.of(
                  new LogicalType.StructField("_SRC", LogicalType.INTERNAL_ID),
                  new LogicalType.StructField("_DST", LogicalType.INTERNAL_ID),
                  new LogicalType.StructField("_LABEL", LogicalType.STRING),
                  new LogicalType.StructField("_ID", LogicalType.INTERNAL_ID),
                  new LogicalType.StructField("w", LogicalType.INT64))));

  /** The complete payload types: {@link #ALL_PAYLOAD_TYPES}, then the nested ones if asked. */
  static List<LogicalType> allPayloadTypes(boolean nested) {
    List<LogicalType> types = new ArrayList<>();
    for (LogicalTypeId type : ALL_PAYLOAD_TYPES) {
      types.add(LogicalType.of(type));
    }
    if (nested) {
      types.addAll(NESTED_PAYLOAD_TYPES);
    }
    return types;
  }

  /** The vector layouts of {@link #ALL_PAYLOAD_TYPES}. */
  static List<VectorLayout> allPayloadLayouts() {
    return allPayloadLayouts(false);
  }

  /** The vector layouts of {@link #allPayloadTypes}. */
  static List<VectorLayout> allPayloadLayouts(boolean nested) {
    List<VectorLayout> layouts = new ArrayList<>();
    for (LogicalType type : allPayloadTypes(nested)) {
      layouts.add(VectorLayouts.of(type));
    }
    return layouts;
  }

  /** The names of the payload columns. */
  static List<String> allPayloadNames(boolean nested) {
    List<String> names = new ArrayList<>();
    for (int i = 0; i < allPayloadTypes(nested).size(); i++) {
      names.add("p" + i);
    }
    return names;
  }

  /**
   * The nested payload values of a build row at {@code offset} of {@code table}, in {@link
   * #NESTED_PAYLOAD_TYPES} order; all null every fifth offset, as the scalar payloads are. The list
   * is empty every third offset, the struct's {@code b} field null at even offsets, and the node's
   * {@code name} null every fourth offset, so a valid value with null fields differs from a null
   * value.
   */
  static List<Object> nestedPayloads(long table, long offset) {
    if (offset % 5 == 0) {
      return java.util.Arrays.asList(null, null, null, null);
    }
    return List.of(
        offset % 3 == 0
            ? NestedTestValues.list()
            : NestedTestValues.list(offset * 10, offset * 10 + 1),
        NestedTestValues.struct(offset, offset % 2 == 0 ? null : "s" + offset),
        NestedTestValues.struct(
            new InternalId(table, offset + 2000), "Person", offset % 4 == 0 ? null : "n" + offset),
        NestedTestValues.struct(
            new InternalId(table, offset),
            new InternalId(table, offset + 1),
            "knows",
            new InternalId(9, offset),
            offset * 2));
  }

  /**
   * Emits internal-ID keys plus one payload column of every value form, derived from the row's
   * offset: fixed widths from the offset, a Boolean by parity, a string {@code v<table>:<offset>}
   * (empty every third offset, null every fifth, as are all payloads of that row), and an internal
   * ID {@code (tableId, offset + 1000)}. With {@code nested}, the {@link #nestedPayloads} columns
   * follow; they are written through {@link NestedTestValues}, which allocates per value.
   */
  static final class AllPayloadIdSource implements PhysicalOperator {
    final int id;
    final long[][][] script;
    final SelectionForm form;
    final boolean payloads;
    final int total;
    final boolean nested;
    private final List<VectorLayout> payloadLayouts;

    AllPayloadIdSource(int id, long[][][] script, SelectionForm form, boolean payloads, int total) {
      this(id, script, form, payloads, total, false);
    }

    AllPayloadIdSource(
        int id,
        long[][][] script,
        SelectionForm form,
        boolean payloads,
        int total,
        boolean nested) {
      this.id = id;
      this.script = script;
      this.form = form;
      this.payloads = payloads;
      this.total = total;
      this.nested = nested;
      this.payloadLayouts = allPayloadLayouts(nested);
    }

    @Override
    public int id() {
      return id;
    }

    @Override
    public PhysicalOperatorType type() {
      return PhysicalOperatorType.TABLE_FUNCTION_CALL;
    }

    @Override
    public List<PhysicalOperator> children() {
      return List.of();
    }

    @Override
    public boolean isSource() {
      return true;
    }

    @Override
    public OperatorSharedState createSharedState(ExecutionContext context) {
      return new TestPlans.NumberSource.Counter();
    }

    @Override
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState child) {
      AtomicInteger next =
          ((TestPlans.NumberSource.Counter) worker.execution().sharedState(id)).next;
      DataChunk chunk = worker.chunk(0);
      ValueVector ids = install(worker, chunk, 0, ID);
      ValueVector[] values =
          this.payloads ? new ValueVector[payloadLayouts.size()] : new ValueVector[0];
      for (int c = 0; c < values.length; c++) {
        values[c] = install(worker, chunk, c + 1, payloadLayouts.get(c));
      }
      return new StreamingState(id, worker) {
        @Override
        public boolean next() {
          worker.checkCancelled(operatorId);
          int pull = next.getAndIncrement();
          if (pull >= total) {
            return false;
          }
          long[][] rows = script[pull % script.length];
          chunk.reset(rows.length);
          VectorView keyView = ids.openWriteView(0, rows.length);
          for (int i = 0; i < rows.length; i++) {
            keyView.setId(i, rows[i][0], rows[i][1]);
          }
          if (payloads) {
            writePayloads(values, rows);
          }
          SelectionWriter writer = chunk.selectionWriter();
          switch (form) {
            case ALL -> chunk.selectAll(rows.length);
            case INDEXED -> {
              MemorySegment positions = writer.beginIndexed(rows.length, (rows.length + 1) / 2);
              int count = 0;
              for (int i = 0; i < rows.length; i += 2) {
                positions.set(NativeLayouts.LE_INT, (long) count++ << 2, i);
              }
              writer.publishIndexed(count);
            }
            case BITMASK -> {
              MemorySegment words = writer.beginBitmask(rows.length);
              for (int i = 0; i < rows.length; i += 3) {
                long at = (long) (i >>> 6) << 3;
                words.set(
                    NativeLayouts.LE_LONG,
                    at,
                    words.get(NativeLayouts.LE_LONG, at) | (1L << (i & 63)));
              }
              writer.publishBitmask();
            }
          }
          return true;
        }

        private void writePayloads(ValueVector[] vectors, long[][] rows) {
          VectorView int8 = vectors[0].openWriteView(0, rows.length);
          VectorView int16 = vectors[1].openWriteView(0, rows.length);
          VectorView int32 = vectors[2].openWriteView(0, rows.length);
          VectorView int64 = vectors[3].openWriteView(0, rows.length);
          VectorView int128 = vectors[4].openWriteView(0, rows.length);
          VectorView bool = vectors[5].openWriteView(0, rows.length);
          ValueVector strings = vectors[6];
          VectorView internalId = vectors[7].openWriteView(0, rows.length);
          for (int i = 0; i < rows.length; i++) {
            long table = rows[i][0];
            long offset = rows[i][1];
            boolean nullPayload = offset % 5 == 0;
            if (nullPayload) {
              int8.setNull(i);
              int16.setNull(i);
              int32.setNull(i);
              int64.setNull(i);
              int128.setNull(i);
              bool.setNull(i);
              strings.appendUtf8(i, new byte[0]);
              strings.setNull(i);
              // An internal ID has no null representation: its layout is non-nullable.
              internalId.setId(i, table, offset + 1000);
              continue;
            }
            int8.setByte(i, (byte) (offset * 3));
            int16.setShort(i, (short) (offset * 257 - 300));
            int32.setInt(i, (int) (offset * 100_003 - 5000));
            int64.setLong(i, offset * 1_000_000_007L - 7);
            int128.setInt128(i, offset * 13 - 5, -offset * 17 + 3);
            bool.setBoolean(i, offset % 2 == 0);
            byte[] text =
                (offset % 3 == 0 ? "" : "v" + table + ":" + offset)
                    .getBytes(StandardCharsets.UTF_8);
            strings.appendUtf8(i, text);
            internalId.setId(i, table, offset + 1000);
          }
          for (int c = ALL_PAYLOAD_TYPES.size(); c < vectors.length; c++) {
            int k = c - ALL_PAYLOAD_TYPES.size();
            List<Object> column = new ArrayList<>();
            for (long[] row : rows) {
              Object value = nestedPayloads(row[0], row[1]).get(k);
              // A node or relationship value's internal-ID fields have no validity, so a null
              // value is written over placeholder fields and then nulled as a whole.
              column.add(value == null && k >= 2 ? nestedPayloads(row[0], 1).get(k) : value);
            }
            vectors[c].resetForReuse();
            NestedTestValues.write(vectors[c], column);
            for (int i = 0; i < rows.length; i++) {
              if (k >= 2 && nestedPayloads(rows[i][0], rows[i][1]).get(k) == null) {
                vectors[c].setNull(i);
              }
            }
          }
        }
      };
    }

    @Override
    public String describe() {
      return "all-payload ids";
    }
  }

  /**
   * A single-key join whose build side carries one payload column of every value form. The build
   * pipeline is {@code [build] -> HashJoinBuild(1)}; the probe pipeline is {@code probe (2) [->
   * Flatten(3)] -> HashJoinProbe} under the operators {@code top} creates. Build slots 1..8 are the
   * payloads and the probe writes them at the same slots of its output chunk.
   */
  static PhysicalPlan singleKeyAllPayloads(
      AllPayloadIdSource build,
      AllPayloadIdSource probe,
      boolean flatProbe,
      long rowLimit,
      TopFactory top) {
    return singleKeyAllPayloads(build, probe, flatProbe, rowLimit, top, false);
  }

  /** {@link #singleKeyAllPayloads} as a left join when {@code leftJoin} (flat probe only). */
  static PhysicalPlan singleKeyAllPayloads(
      AllPayloadIdSource build,
      AllPayloadIdSource probe,
      boolean flatProbe,
      long rowLimit,
      TopFactory top,
      boolean leftJoin) {
    return singleKeyAllPayloads(build, probe, flatProbe, rowLimit, top, leftJoin, false);
  }

  /**
   * {@link #singleKeyAllPayloads} whose inner flat probe, when {@code batched}, writes the payloads
   * into a second, unflat chunk and passes all matches of one probe tuple in one batch. The top
   * operator then reads the key at {@code (0, 0)} and payload {@code c} at {@code (1, c)}.
   */
  static PhysicalPlan singleKeyAllPayloads(
      AllPayloadIdSource build,
      AllPayloadIdSource probe,
      boolean flatProbe,
      long rowLimit,
      TopFactory top,
      boolean leftJoin,
      boolean batched) {
    if (batched && (!flatProbe || leftJoin)) {
      throw new IllegalArgumentException("only an inner flat probe batches its matches");
    }
    int sinkId = build.id + 1;
    if (probe.id != sinkId + 1) {
      throw new IllegalArgumentException("the probe source must have ID " + (sinkId + 1));
    }
    List<LogicalType> payloadTypes = allPayloadTypes(build.nested);
    List<LogicalTypeId> types = new ArrayList<>();
    types.add(LogicalTypeId.INTERNAL_ID);
    for (LogicalType type : payloadTypes) {
      types.add(type.id());
    }
    LogicalTypeId[] typeArray = types.toArray(LogicalTypeId[]::new);
    ResultSetDescriptor buildDescriptor = new ResultSetDescriptor(List.of(chunk(false, typeArray)));
    ResultSetDescriptor probeDescriptor =
        batched
            ? new ResultSetDescriptor(
                List.of(
                    chunk(true, typeArray),
                    chunk(false, types.subList(1, types.size()).toArray(LogicalTypeId[]::new))))
            : new ResultSetDescriptor(List.of(chunk(flatProbe, typeArray)));
    List<DataPos> payloadPositions = new ArrayList<>();
    List<DataPos> payloadOutputs = new ArrayList<>();
    for (int c = 0; c < payloadTypes.size(); c++) {
      payloadPositions.add(new DataPos(0, c + 1));
      payloadOutputs.add(batched ? new DataPos(1, c) : new DataPos(0, c + 1));
    }
    int joinId = probe.id + (flatProbe ? 2 : 1);
    HashJoinBuild sink =
        new HashJoinBuild(
            sinkId,
            joinId,
            build,
            List.of("k"),
            List.of(new DataPos(0, 0)),
            allPayloadNames(build.nested),
            payloadPositions,
            allPayloadLayouts(build.nested),
            List.of(),
            List.of(),
            buildDescriptor,
            !flatProbe,
            rowLimit);
    List<PhysicalOperator> probeChain = new ArrayList<>();
    probeChain.add(probe);
    PhysicalOperator input = probe;
    int next = probe.id + 1;
    if (flatProbe) {
      input = new Flatten(next++, probe, 0, new int[] {0});
      probeChain.add(input);
    }
    HashJoinProbe join =
        new HashJoinProbe(
            next++,
            input,
            sink,
            List.of("k"),
            List.of(new DataPos(0, 0)),
            !flatProbe,
            payloadOutputs,
            List.of(),
            batched ? 1 : -1,
            false,
            batched,
            "NONE",
            batched ? new int[] {0, 1} : new int[] {0},
            leftJoin ? HashJoinProbe.Mode.LEFT : HashJoinProbe.Mode.INNER,
            null);
    List<DataPos> outputs = new ArrayList<>();
    outputs.add(new DataPos(0, 0));
    outputs.addAll(payloadOutputs);
    PhysicalOperator end = top.create(join, next, types, outputs, probeDescriptor);
    List<PhysicalOperator> above = new ArrayList<>();
    for (PhysicalOperator operator = end;
        operator != join;
        operator = operator.children().getFirst()) {
      above.addFirst(operator);
    }
    probeChain.add(join);
    probeChain.addAll(above);
    List<PhysicalOperator> buildChain = List.of(build, sink);
    return twoPipelines(buildChain, buildDescriptor, probeChain, probeDescriptor);
  }

  /** Passes every batch through after setting the result set's multiplicity. */
  static PhysicalOperator multiplicity(int id, PhysicalOperator child, long multiplicity) {
    return new PhysicalOperator() {
      @Override
      public int id() {
        return id;
      }

      @Override
      public PhysicalOperatorType type() {
        return PhysicalOperatorType.FILTER;
      }

      @Override
      public List<PhysicalOperator> children() {
        return List.of(child);
      }

      @Override
      public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
        return new StreamingState(id, worker) {
          @Override
          public boolean next() {
            if (!input.getNextTuple()) {
              return false;
            }
            worker.resultSet().setMultiplicity(multiplicity);
            return true;
          }
        };
      }

      @Override
      public String describe() {
        return "multiplicity=" + multiplicity;
      }
    };
  }

  /**
   * Asserts that every scope below {@code query} has closed with no owner or lease left: the
   * execution released its buffers itself, before the query scope's own close could sweep them.
   */
  static void assertScopesReleased(MemoryScope query) {
    for (MemoryScope child : query.children()) {
      if (!child.isClosed() || child.registeredOwners() != 0 || child.registeredLeases() != 0) {
        throw new AssertionError(
            "scope "
                + child.name()
                + " closed="
                + child.isClosed()
                + " owners="
                + child.registeredOwners()
                + " leases="
                + child.registeredLeases());
      }
      assertScopesReleased(child);
    }
  }

  static ValueVector install(WorkerContext worker, DataChunk chunk, int slot, VectorLayout layout) {
    ValueVector vector =
        ValueVector.allocate(
            layout, chunk.capacity(), chunk.state(), worker.governor(), worker.scope());
    chunk.setVector(slot, vector);
    return vector;
  }

  static ResultSetDescriptor.ChunkDescriptor chunk(boolean flat, LogicalTypeId... types) {
    List<String> names = new ArrayList<>();
    for (int i = 0; i < types.length; i++) {
      names.add("v" + i);
    }
    return new ResultSetDescriptor.ChunkDescriptor(false, flat, names, List.of(types), false);
  }

  /**
   * A single-key join. The build pipeline is {@code buildChain} (IDs {@code 0..m-1}, source first,
   * its last operator writing chunk 0) ending in {@code HashJoinBuild(m)}; the probe pipeline is
   * {@code probe} (ID {@code m+1}) {@code [-> Flatten(m+2)] -> HashJoinProbe} under the operators
   * {@code top} creates, whose result is the probe pipeline's sink. With payloads the build stores
   * slots 1 and 2 of chunk 0 and the probe writes them at slots 1 and 2 of its key chunk.
   */
  static PhysicalPlan singleKey(
      List<PhysicalOperator> buildChain,
      IdSource probe,
      boolean flatProbe,
      boolean payloads,
      long rowLimit,
      TopFactory top) {
    return singleKey(buildChain, probe, flatProbe, payloads, rowLimit, top, false);
  }

  /** {@link #singleKey} as a left join when {@code leftJoin}, which needs a flat probe key. */
  static PhysicalPlan singleKey(
      List<PhysicalOperator> buildChain,
      IdSource probe,
      boolean flatProbe,
      boolean payloads,
      long rowLimit,
      TopFactory top,
      boolean leftJoin) {
    return singleKey(buildChain, probe, flatProbe, payloads, rowLimit, top, leftJoin, 1);
  }

  /**
   * {@link #singleKey(List, IdSource, boolean, boolean, long, TopFactory, boolean)} whose probe
   * batches pass through {@link #multiplicity} with {@code probeMultiplicity} just below the probe
   * operator, when it is not 1; that operator takes the ID before the probe's.
   */
  static PhysicalPlan singleKey(
      List<PhysicalOperator> buildChain,
      IdSource probe,
      boolean flatProbe,
      boolean payloads,
      long rowLimit,
      TopFactory top,
      boolean leftJoin,
      long probeMultiplicity) {
    return singleKey(
        buildChain, probe, flatProbe, payloads, rowLimit, top, leftJoin, probeMultiplicity, false);
  }

  /**
   * {@link #singleKey(List, IdSource, boolean, boolean, long, TopFactory, boolean, long)} whose
   * build stores weights when {@code weighted} ({@link HashTable#enableWeights}); its probe key is
   * then flat.
   */
  static PhysicalPlan singleKey(
      List<PhysicalOperator> buildChain,
      IdSource probe,
      boolean flatProbe,
      boolean payloads,
      long rowLimit,
      TopFactory top,
      boolean leftJoin,
      long probeMultiplicity,
      boolean weighted) {
    int sinkId = buildChain.size();
    if (probe.id != sinkId + 1) {
      throw new IllegalArgumentException("the probe source must have ID " + (sinkId + 1));
    }
    LogicalTypeId[] types =
        payloads
            ? new LogicalTypeId[] {
              LogicalTypeId.INTERNAL_ID, LogicalTypeId.INT64, LogicalTypeId.STRING
            }
            : new LogicalTypeId[] {LogicalTypeId.INTERNAL_ID};
    ResultSetDescriptor buildDescriptor = new ResultSetDescriptor(List.of(chunk(false, types)));
    ResultSetDescriptor probeDescriptor = new ResultSetDescriptor(List.of(chunk(flatProbe, types)));
    List<DataPos> payloadPositions =
        payloads ? List.of(new DataPos(0, 1), new DataPos(0, 2)) : List.of();
    boolean multiplied = probeMultiplicity != 1;
    int joinId = probe.id + (flatProbe ? 2 : 1) + (multiplied ? 1 : 0);
    HashJoinBuild sink =
        new HashJoinBuild(
            sinkId,
            joinId,
            buildChain.getLast(),
            List.of("k"),
            List.of(new DataPos(0, 0)),
            payloads ? List.of("n", "s") : List.of(),
            payloadPositions,
            payloads ? List.of(INT64, STRING) : List.of(),
            List.of(),
            List.of(),
            buildDescriptor,
            !flatProbe,
            rowLimit,
            false,
            -1,
            weighted);
    List<PhysicalOperator> probeChain = new ArrayList<>();
    probeChain.add(probe);
    PhysicalOperator input = probe;
    int next = probe.id + 1;
    if (flatProbe) {
      input = new Flatten(next++, probe, 0, new int[] {0});
      probeChain.add(input);
    }
    if (multiplied) {
      input = multiplicity(next++, input, probeMultiplicity);
      probeChain.add(input);
    }
    HashJoinProbe join =
        new HashJoinProbe(
            next++,
            input,
            sink,
            List.of("k"),
            List.of(new DataPos(0, 0)),
            !flatProbe,
            payloadPositions,
            List.of(),
            -1,
            false,
            "NONE",
            new int[] {0},
            leftJoin ? HashJoinProbe.Mode.LEFT : HashJoinProbe.Mode.INNER,
            null);
    List<DataPos> outputs = new ArrayList<>();
    for (int i = 0; i < types.length; i++) {
      outputs.add(new DataPos(0, i));
    }
    PhysicalOperator end = top.create(join, next, List.of(types), outputs, probeDescriptor);
    List<PhysicalOperator> above = new ArrayList<>();
    for (PhysicalOperator operator = end;
        operator != join;
        operator = operator.children().getFirst()) {
      above.addFirst(operator);
    }
    probeChain.add(join);
    probeChain.addAll(above);
    List<PhysicalOperator> build = new ArrayList<>(buildChain);
    build.add(sink);
    return twoPipelines(build, buildDescriptor, probeChain, probeDescriptor);
  }

  /**
   * A single-key inner join whose flat probe tuples' matches are batched ({@code batchMatches}):
   * the build stores slots 1 and 2 of chunk 0 as payloads, which the probe writes into the unflat
   * new group, chunk 1, of its pipeline; the probe key is flat (a flatten over the source). The
   * collector reads the key and both payloads. With {@code weighted} the build stores weights.
   */
  static PhysicalPlan batchedSingleKey(
      List<PhysicalOperator> buildChain, IdSource probe, boolean weighted) {
    int sinkId = buildChain.size();
    if (probe.id != sinkId + 1) {
      throw new IllegalArgumentException("the probe source must have ID " + (sinkId + 1));
    }
    LogicalTypeId[] buildTypes = {
      LogicalTypeId.INTERNAL_ID, LogicalTypeId.INT64, LogicalTypeId.STRING
    };
    ResultSetDescriptor buildDescriptor =
        new ResultSetDescriptor(List.of(chunk(false, buildTypes)));
    ResultSetDescriptor probeDescriptor =
        new ResultSetDescriptor(
            List.of(
                chunk(false, LogicalTypeId.INTERNAL_ID),
                chunk(false, LogicalTypeId.INT64, LogicalTypeId.STRING)));
    int joinId = probe.id + 2;
    HashJoinBuild sink =
        new HashJoinBuild(
            sinkId,
            joinId,
            buildChain.getLast(),
            List.of("k"),
            List.of(new DataPos(0, 0)),
            List.of("n", "s"),
            List.of(new DataPos(0, 1), new DataPos(0, 2)),
            List.of(INT64, STRING),
            List.of(),
            List.of(),
            buildDescriptor,
            false,
            HashTable.NO_ROW_LIMIT,
            false,
            -1,
            weighted);
    Flatten flatten = new Flatten(probe.id + 1, probe, 0, new int[] {0});
    List<DataPos> payloadOutputs = List.of(new DataPos(1, 0), new DataPos(1, 1));
    HashJoinProbe join =
        new HashJoinProbe(
            joinId,
            flatten,
            sink,
            List.of("k"),
            List.of(new DataPos(0, 0)),
            false,
            payloadOutputs,
            List.of(),
            1,
            false,
            true,
            "NONE",
            new int[] {0, 1},
            HashJoinProbe.Mode.INNER,
            null);
    List<DataPos> outputs = List.of(new DataPos(0, 0), new DataPos(1, 0), new DataPos(1, 1));
    PhysicalOperator end =
        collector()
            .create(
                join,
                joinId + 1,
                List.of(LogicalTypeId.INTERNAL_ID, LogicalTypeId.INT64, LogicalTypeId.STRING),
                outputs,
                probeDescriptor);
    List<PhysicalOperator> build = new ArrayList<>(buildChain);
    build.add(sink);
    return twoPipelines(
        build, buildDescriptor, List.of(probe, flatten, join, end), probeDescriptor);
  }

  /**
   * A single-key mark or count join over {@code buildChain}, laid out as {@link #singleKey}. A mark
   * join stores no payload and writes its {@code BOOL} mark at slot 1 of the key chunk. A count
   * join stores the build source's number column (slot 1) as its count and writes it at slot 1 of
   * the key chunk, or {@code 0} for an unmatched probe tuple; its probe key is flat.
   */
  static PhysicalPlan singleKeyMarkOrCount(
      List<PhysicalOperator> buildChain,
      IdSource probe,
      boolean flatProbe,
      HashJoinProbe.Mode mode,
      TopFactory top) {
    return singleKeyMarkOrCount(buildChain, probe, flatProbe, mode, top, false);
  }

  /** {@link #singleKeyMarkOrCount} whose build stores weights when {@code weighted}. */
  static PhysicalPlan singleKeyMarkOrCount(
      List<PhysicalOperator> buildChain,
      IdSource probe,
      boolean flatProbe,
      HashJoinProbe.Mode mode,
      TopFactory top,
      boolean weighted) {
    boolean mark = mode == HashJoinProbe.Mode.MARK;
    if (!mark && mode != HashJoinProbe.Mode.COUNT) {
      throw new IllegalArgumentException("a mark or count join, got " + mode);
    }
    int sinkId = buildChain.size();
    if (probe.id != sinkId + 1) {
      throw new IllegalArgumentException("the probe source must have ID " + (sinkId + 1));
    }
    LogicalTypeId[] buildTypes =
        mark
            ? new LogicalTypeId[] {LogicalTypeId.INTERNAL_ID}
            : new LogicalTypeId[] {
              LogicalTypeId.INTERNAL_ID, LogicalTypeId.INT64, LogicalTypeId.STRING
            };
    LogicalTypeId[] types =
        new LogicalTypeId[] {
          LogicalTypeId.INTERNAL_ID, mark ? LogicalTypeId.BOOL : LogicalTypeId.INT64
        };
    ResultSetDescriptor buildDescriptor =
        new ResultSetDescriptor(List.of(chunk(false, buildTypes)));
    ResultSetDescriptor probeDescriptor = new ResultSetDescriptor(List.of(chunk(flatProbe, types)));
    List<DataPos> payloadPositions = mark ? List.of() : List.of(new DataPos(0, 1));
    int joinId = probe.id + (flatProbe ? 2 : 1);
    HashJoinBuild sink =
        new HashJoinBuild(
            sinkId,
            joinId,
            buildChain.getLast(),
            List.of("k"),
            List.of(new DataPos(0, 0)),
            mark ? List.of() : List.of("count"),
            payloadPositions,
            mark ? List.of() : List.of(INT64),
            List.of(),
            List.of(),
            buildDescriptor,
            !flatProbe,
            HashTable.NO_ROW_LIMIT,
            false,
            -1,
            weighted);
    List<PhysicalOperator> probeChain = new ArrayList<>();
    probeChain.add(probe);
    PhysicalOperator input = probe;
    int next = probe.id + 1;
    if (flatProbe) {
      input = new Flatten(next++, probe, 0, new int[] {0});
      probeChain.add(input);
    }
    HashJoinProbe join =
        new HashJoinProbe(
            next++,
            input,
            sink,
            List.of("k"),
            List.of(new DataPos(0, 0)),
            !flatProbe,
            payloadPositions,
            List.of(),
            -1,
            false,
            "NONE",
            new int[] {0},
            mode,
            mark ? new DataPos(0, 1) : null);
    List<DataPos> outputs = List.of(new DataPos(0, 0), new DataPos(0, 1));
    PhysicalOperator end = top.create(join, next, List.of(types), outputs, probeDescriptor);
    List<PhysicalOperator> above = new ArrayList<>();
    for (PhysicalOperator operator = end;
        operator != join;
        operator = operator.children().getFirst()) {
      above.addFirst(operator);
    }
    probeChain.add(join);
    probeChain.addAll(above);
    List<PhysicalOperator> build = new ArrayList<>(buildChain);
    build.add(sink);
    return twoPipelines(build, buildDescriptor, probeChain, probeDescriptor);
  }

  /** Builds the top of a probe pipeline: a root collector or a test sink. */
  interface TopFactory {
    PhysicalOperator create(
        PhysicalOperator child,
        int id,
        List<LogicalTypeId> types,
        List<DataPos> outputs,
        ResultSetDescriptor descriptor);
  }

  static TopFactory collector() {
    return (child, id, types, outputs, descriptor) -> {
      List<String> names = new ArrayList<>();
      TreeSetOfChunks chunks = new TreeSetOfChunks();
      for (int i = 0; i < types.size(); i++) {
        names.add("v" + i);
        chunks.add(outputs.get(i).chunkPosition());
      }
      return new ResultCollector(
          id, child, true, names, types, outputs, chunks.toArray(), descriptor);
    };
  }

  /**
   * A root collector over the complete column types {@code types}, which a nested column needs; the
   * type IDs the plan passes are ignored. Internal-ID columns flagged in {@code nullableIds} keep
   * their nulls, as the mapper's collector does for a nullable expression.
   */
  static TopFactory collector(List<LogicalType> types, boolean[] nullableIds) {
    return (child, id, ignoredIds, outputs, descriptor) -> {
      List<String> names = new ArrayList<>();
      TreeSetOfChunks chunks = new TreeSetOfChunks();
      for (int i = 0; i < types.size(); i++) {
        names.add("v" + i);
        chunks.add(outputs.get(i).chunkPosition());
      }
      return ResultCollector.withTypes(
          id, child, true, names, types, outputs, chunks.toArray(), descriptor, nullableIds);
    };
  }

  static TopFactory counting() {
    return (child, id, types, outputs, descriptor) ->
        new TestPlans.CountingSink(id, child, new int[] {0}, false, null);
  }

  /** The sorted distinct chunk positions of the outputs. */
  static final class TreeSetOfChunks {
    private final java.util.TreeSet<Integer> chunks = new java.util.TreeSet<>();

    void add(int chunk) {
      chunks.add(chunk);
    }

    int[] toArray() {
      return chunks.stream().mapToInt(Integer::intValue).toArray();
    }
  }

  static PhysicalPlan twoPipelines(
      List<PhysicalOperator> buildChain,
      ResultSetDescriptor buildDescriptor,
      List<PhysicalOperator> probeChain,
      ResultSetDescriptor probeDescriptor) {
    Pipeline buildPipeline = new Pipeline(0, buildChain, List.of(), buildDescriptor, List.of());
    List<PhysicalOperator> chain = new ArrayList<>(probeChain);
    Pipeline probePipeline =
        new Pipeline(1, chain, List.of(buildPipeline), probeDescriptor, List.of());
    List<PhysicalOperator> all = new ArrayList<>(buildChain);
    all.addAll(chain);
    return new PhysicalPlan(
        chain.getLast(), List.of(buildPipeline, probePipeline), TestPlans.byId(all), List.of("v"));
  }

  /** Which build key groups a {@link #twoKeys} plan flattens before its build sink. */
  enum BuildKeys {
    /** Key {@code a} unflat, key {@code b} flattened. */
    UNFLAT_FIRST,
    /** Key {@code a} flattened, key {@code b} unflat. */
    FLAT_FIRST,
    /** Both keys flattened: one build tuple per batch. */
    ALL_FLAT
  }

  /**
   * A two-key join closing a cycle, with {@link BuildKeys#UNFLAT_FIRST} build keys.
   *
   * @see #twoKeys(BuildKeys, IdSource, IdSource)
   */
  static PhysicalPlan twoKeys(IdSource build, IdSource probe) {
    return twoKeys(BuildKeys.UNFLAT_FIRST, build, probe);
  }

  /**
   * A two-key join closing a cycle: the build source's chunk 0 (key {@code a}) and chunk 1 (key
   * {@code b}), flattened as {@code arrangement} says, and the probe source's chunks 0 and 1, both
   * flattened. The build source has ID 0, its flattens the next IDs, then the build sink; the probe
   * source must take the ID after the sink. The collector returns the probe's {@code (a, b)} per
   * match.
   */
  static PhysicalPlan twoKeys(BuildKeys arrangement, IdSource build, IdSource probe) {
    return twoKeys(arrangement, build, probe, false);
  }

  /**
   * {@link #twoKeys(BuildKeys, IdSource, IdSource)} as a left join whose build stores the build
   * source's payloads (chunk 0 slots 1 and 2, which {@code build} must write), written at the same
   * slots of the probe's chunk 0. The collector returns {@code a|number|label|b} per output tuple.
   */
  static PhysicalPlan twoKeysLeft(BuildKeys arrangement, IdSource build, IdSource probe) {
    if (!build.payloads) {
      throw new IllegalArgumentException("the build source must write payloads");
    }
    return twoKeys(arrangement, build, probe, true);
  }

  private static PhysicalPlan twoKeys(
      BuildKeys arrangement, IdSource build, IdSource probe, boolean leftJoin) {
    boolean flatA = arrangement != BuildKeys.UNFLAT_FIRST;
    boolean flatB = arrangement != BuildKeys.FLAT_FIRST;
    LogicalTypeId[] keyChunk =
        leftJoin
            ? new LogicalTypeId[] {
              LogicalTypeId.INTERNAL_ID, LogicalTypeId.INT64, LogicalTypeId.STRING
            }
            : new LogicalTypeId[] {LogicalTypeId.INTERNAL_ID};
    ResultSetDescriptor buildDescriptor =
        new ResultSetDescriptor(
            List.of(chunk(flatA, keyChunk), chunk(flatB, LogicalTypeId.INTERNAL_ID)));
    ResultSetDescriptor probeDescriptor =
        new ResultSetDescriptor(
            List.of(chunk(true, keyChunk), chunk(true, LogicalTypeId.INTERNAL_ID)));
    List<DataPos> payloadPositions =
        leftJoin ? List.of(new DataPos(0, 1), new DataPos(0, 2)) : List.of();
    List<PhysicalOperator> buildChain = new ArrayList<>(List.of(build));
    int next = build.id + 1;
    if (flatA) {
      buildChain.add(new Flatten(next++, buildChain.getLast(), 0, new int[] {0, 1}));
    }
    if (flatB) {
      buildChain.add(new Flatten(next++, buildChain.getLast(), 1, new int[] {0, 1}));
    }
    int sinkId = next++;
    if (probe.id != next) {
      throw new IllegalArgumentException("the probe source must take ID " + next);
    }
    int joinId = probe.id + 3;
    List<DataPos> keys = List.of(new DataPos(0, 0), new DataPos(1, 0));
    HashJoinBuild sink =
        new HashJoinBuild(
            sinkId,
            joinId,
            buildChain.getLast(),
            List.of("a", "b"),
            keys,
            leftJoin ? List.of("n", "s") : List.of(),
            payloadPositions,
            leftJoin ? List.of(INT64, STRING) : List.of(),
            List.of(),
            List.of(),
            buildDescriptor,
            false,
            HashTable.NO_ROW_LIMIT);
    buildChain.add(sink);
    Flatten first = new Flatten(probe.id + 1, probe, 0, new int[] {0, 1});
    Flatten second = new Flatten(probe.id + 2, first, 1, new int[] {0, 1});
    HashJoinProbe join =
        new HashJoinProbe(
            joinId,
            second,
            sink,
            List.of("a", "b"),
            keys,
            false,
            payloadPositions,
            List.of(),
            -1,
            false,
            "NONE",
            new int[] {0, 1},
            leftJoin ? HashJoinProbe.Mode.LEFT : HashJoinProbe.Mode.INNER,
            null);
    List<String> names = leftJoin ? List.of("a", "n", "s", "b") : List.of("a", "b");
    ResultCollector collector =
        leftJoin
            ? new ResultCollector(
                joinId + 1,
                join,
                true,
                names,
                List.of(
                    LogicalTypeId.INTERNAL_ID,
                    LogicalTypeId.INT64,
                    LogicalTypeId.STRING,
                    LogicalTypeId.INTERNAL_ID),
                List.of(new DataPos(0, 0), new DataPos(0, 1), new DataPos(0, 2), new DataPos(1, 0)),
                new int[] {0, 1},
                probeDescriptor)
            : new ResultCollector(
                joinId + 1,
                join,
                true,
                names,
                List.of(LogicalTypeId.INTERNAL_ID, LogicalTypeId.INTERNAL_ID),
                keys,
                new int[] {0, 1},
                probeDescriptor);
    PhysicalPlan plan =
        twoPipelines(
            buildChain,
            buildDescriptor,
            List.of(probe, first, second, join, collector),
            probeDescriptor);
    return new PhysicalPlan(collector, plan.pipelines(), TestPlans.byId(allOperators(plan)), names);
  }

  /**
   * A two-key join whose keys are both the build source's unflat chunk-0 IDs and both the probe
   * source's flattened chunk-0 IDs: the build combines two hashes over one unflat group. IDs: build
   * source 0, sink 1, probe source 2, flatten 3, probe 4, collector 5. The collector returns the
   * probe's key twice per match.
   */
  static PhysicalPlan sameGroupKeys(IdSource build, IdSource probe) {
    ResultSetDescriptor buildDescriptor =
        new ResultSetDescriptor(List.of(chunk(false, LogicalTypeId.INTERNAL_ID)));
    ResultSetDescriptor probeDescriptor =
        new ResultSetDescriptor(List.of(chunk(true, LogicalTypeId.INTERNAL_ID)));
    List<DataPos> keys = List.of(new DataPos(0, 0), new DataPos(0, 0));
    HashJoinBuild sink =
        new HashJoinBuild(
            1,
            4,
            build,
            List.of("a", "a2"),
            keys,
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            buildDescriptor,
            false,
            HashTable.NO_ROW_LIMIT);
    Flatten flatten = new Flatten(3, probe, 0, new int[] {0});
    HashJoinProbe join =
        new HashJoinProbe(
            4,
            flatten,
            sink,
            List.of("a", "a2"),
            keys,
            false,
            List.of(),
            List.of(),
            -1,
            false,
            "NONE",
            new int[] {0},
            HashJoinProbe.Mode.INNER,
            null);
    ResultCollector collector =
        new ResultCollector(
            5,
            join,
            true,
            List.of("a", "a2"),
            List.of(LogicalTypeId.INTERNAL_ID, LogicalTypeId.INTERNAL_ID),
            keys,
            new int[] {0},
            probeDescriptor);
    return twoPipelines(
        List.of(build, sink),
        buildDescriptor,
        List.of(probe, flatten, join, collector),
        probeDescriptor);
  }

  private static List<PhysicalOperator> allOperators(PhysicalPlan plan) {
    List<PhysicalOperator> all = new ArrayList<>();
    for (Pipeline pipeline : plan.pipelines()) {
      all.addAll(pipeline.operators());
    }
    return all;
  }

  /**
   * A join whose build side has the unflat key group in chunk 0 and a list payload group in chunk
   * 1: the flattened probe key in chunk 0 receives every match, with the build batch's chunk-1 IDs
   * restored as an unflat output chunk 1.
   */
  static PhysicalPlan listPayload(IdSource build, IdSource probe) {
    return listPayload(build, probe, false);
  }

  /**
   * {@link #listPayload(IdSource, IdSource)}, with the build key flattened first when {@code
   * flatKey}: the build pipeline is then source 0, flatten 1, sink 2, and the probe source takes ID
   * 3; each build tuple stores the chunk-1 list group once.
   */
  static PhysicalPlan listPayload(IdSource build, IdSource probe, boolean flatKey) {
    ResultSetDescriptor descriptor =
        new ResultSetDescriptor(
            List.of(
                chunk(flatKey, LogicalTypeId.INTERNAL_ID),
                chunk(false, LogicalTypeId.INTERNAL_ID)));
    List<PhysicalOperator> buildChain = new ArrayList<>(List.of(build));
    if (flatKey) {
      buildChain.add(new Flatten(1, build, 0, new int[] {0}));
    }
    int sinkId = buildChain.size();
    if (probe.id != sinkId + 1) {
      throw new IllegalArgumentException("the probe source must take ID " + (sinkId + 1));
    }
    ResultSetDescriptor probeDescriptor =
        new ResultSetDescriptor(
            List.of(
                chunk(true, LogicalTypeId.INTERNAL_ID), chunk(false, LogicalTypeId.INTERNAL_ID)));
    HashJoinBuild sink =
        new HashJoinBuild(
            sinkId,
            sinkId + 3,
            buildChain.getLast(),
            List.of("k"),
            List.of(new DataPos(0, 0)),
            List.of(),
            List.of(),
            List.of(),
            List.of(List.of(new DataPos(1, 0))),
            List.of(List.of(ID)),
            descriptor,
            false,
            HashTable.NO_ROW_LIMIT);
    buildChain.add(sink);
    Flatten flatten = new Flatten(sinkId + 2, probe, 0, new int[] {0});
    HashJoinProbe join =
        new HashJoinProbe(
            sinkId + 3,
            flatten,
            sink,
            List.of("k"),
            List.of(new DataPos(0, 0)),
            false,
            List.of(),
            List.of(List.of(new DataPos(1, 0))),
            -1,
            false,
            "NONE",
            new int[] {0, 1},
            HashJoinProbe.Mode.INNER,
            null);
    ResultCollector collector =
        new ResultCollector(
            sinkId + 4,
            join,
            true,
            List.of("k", "x"),
            List.of(LogicalTypeId.INTERNAL_ID, LogicalTypeId.INTERNAL_ID),
            List.of(new DataPos(0, 0), new DataPos(1, 0)),
            new int[] {0, 1},
            probeDescriptor);
    return twoPipelines(
        buildChain, descriptor, List.of(probe, flatten, join, collector), probeDescriptor);
  }

  /** One execution's rendered rows (sorted) and profile. */
  record Outcome(List<String> rows, QueryProfile profile) {}

  /** Executes {@code plan} and checks that every native byte returns to the governor. */
  static Outcome run(PhysicalPlan plan, ExecutionOptions options, MemoryGovernor governor) {
    long baseline = governor.outstandingBytes();
    MemoryScope scope = MemoryScope.create("join-test", ScopeRole.QUERY);
    ExecutionContext context = TestPlans.context(governor, scope, options);
    List<String> rows = new ArrayList<>();
    try (TaskScheduler scheduler = TaskScheduler.create(options.maxThreads())) {
      ResultBatches.Drained table;
      try {
        table = ResultBatches.execute(scheduler, plan, context);
      } finally {
        scope.close();
      }
      try (table) {
        for (long row = 0; row < table.rowCount(); row++) {
          List<String> values = new ArrayList<>();
          for (int column = 0; column < table.columnCount(); column++) {
            values.add(render(table, row, column));
          }
          rows.add(String.join("|", values));
        }
      }
    }
    if (governor.outstandingBytes() != baseline) {
      throw new AssertionError(
          "native bytes did not return to the baseline: "
              + governor.outstandingBytes()
              + " != "
              + baseline);
    }
    rows.sort(null);
    return new Outcome(rows, context.profile());
  }

  static String render(ResultBatches.Drained table, long row, int column) {
    if (table.isNull(row, column)) {
      return "null";
    }
    return switch (table.columnType(column)) {
      case INTERNAL_ID -> {
        InternalId id = table.getInternalId(row, column);
        yield id.tableId() + ":" + id.offset();
      }
      case STRING -> table.getString(row, column);
      case BOOL -> Boolean.toString(table.getBoolean(row, column));
      default -> Long.toString(table.getLong(row, column));
    };
  }

  static String render(long[] id) {
    return id[0] + ":" + id[1];
  }
}
