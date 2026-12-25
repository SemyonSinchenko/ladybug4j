package io.github.semyonsinchenko.ladybug4j.processor.accumulate;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * One worker's accumulated tuples: native {@code FactorizedTable} ({@code
 * src/processor/result/factorized_table.cpp}). The tuple buffer holds one row per stored tuple: the
 * flat payload columns, then for each list group the first row and the row count of the tuple's
 * list in that group's list buffer, both {@code INT64}. Each list buffer holds the payload columns
 * of one unflat input group, every list appended once and referenced by the tuple rows that repeat
 * it for multiplicity. A table without list groups is a plain table of flat rows.
 *
 * <p>Lifetime: worker-local while its accumulate's worker appends; handed to the collector's shared
 * state at {@code combine} and closed with it. Every buffer lives in the worker's sink scope.
 */
public final class FactorizedTable implements AutoCloseable {

  /** The layout of a list reference column, a first row or a row count. */
  public static final VectorLayout LIST_REFERENCE = VectorLayout.fixedWidth(8, false);

  /**
   * Where an accumulate's payloads are stored: {@code flatPayloads} in the tuple buffer's leading
   * columns, {@code listPayloads[g]} in list group {@code g}'s buffer, each in column order.
   */
  public static final class Shape {

    private final int[] flatPayloads;
    private final int[][] listPayloads;

    public Shape(int[] flatPayloads, int[][] listPayloads) {
      this.flatPayloads = flatPayloads.clone();
      this.listPayloads = new int[listPayloads.length][];
      for (int g = 0; g < listPayloads.length; g++) {
        this.listPayloads[g] = listPayloads[g].clone();
      }
    }

    /** Every payload a flat column of the tuple buffer, in payload order. */
    public static Shape flat(int payloads) {
      int[] columns = new int[payloads];
      for (int i = 0; i < payloads; i++) {
        columns[i] = i;
      }
      return new Shape(columns, new int[0][]);
    }

    public int listGroups() {
      return listPayloads.length;
    }

    public int flatColumns() {
      return flatPayloads.length;
    }

    /** The payload stored in flat column {@code column} of the tuple buffer. */
    public int flatPayload(int column) {
      return flatPayloads[column];
    }

    /** The payloads stored in list group {@code group}, in column order. */
    public int[] listPayloads(int group) {
      return listPayloads[group].clone();
    }

    /** The tuple-buffer column of list group {@code group}'s first list row. */
    int startColumn(int group) {
      return flatPayloads.length + 2 * group;
    }

    /** The tuple-buffer column of list group {@code group}'s list row count. */
    int countColumn(int group) {
      return flatPayloads.length + 2 * group + 1;
    }

    /** The tuple-buffer column of {@code payload}, or -1 when a list group stores it. */
    public int tupleColumn(int payload) {
      for (int c = 0; c < flatPayloads.length; c++) {
        if (flatPayloads[c] == payload) {
          return c;
        }
      }
      return -1;
    }

    /**
     * The tuple buffer's column layouts: the flat payloads', then two list references per group.
     */
    public List<VectorLayout> tupleLayouts(List<VectorLayout> payloadLayouts) {
      List<VectorLayout> layouts = new ArrayList<>();
      for (int payload : flatPayloads) {
        layouts.add(payloadLayouts.get(payload));
      }
      for (int g = 0; g < listPayloads.length; g++) {
        layouts.add(LIST_REFERENCE);
        layouts.add(LIST_REFERENCE);
      }
      return List.copyOf(layouts);
    }

    /** The tuple buffer's column names: the flat payloads', then each group's list references. */
    public List<String> tupleNames(List<String> payloadNames) {
      List<String> names = new ArrayList<>();
      for (int payload : flatPayloads) {
        names.add(payloadNames.get(payload));
      }
      for (int g = 0; g < listPayloads.length; g++) {
        names.add("list " + g + " start");
        names.add("list " + g + " rows");
      }
      return List.copyOf(names);
    }

    /** The layouts of list group {@code group}'s columns. */
    List<VectorLayout> listLayouts(List<VectorLayout> payloadLayouts, int group) {
      List<VectorLayout> layouts = new ArrayList<>();
      for (int payload : listPayloads[group]) {
        layouts.add(payloadLayouts.get(payload));
      }
      return List.copyOf(layouts);
    }

    @Override
    public String toString() {
      return "flat="
          + Arrays.toString(flatPayloads)
          + " lists="
          + Arrays.deepToString(listPayloads);
    }
  }

  private final Shape shape;
  private final RowBuffer tuples;
  private final RowBuffer[] lists;

  private FactorizedTable(Shape shape, RowBuffer tuples, RowBuffer[] lists) {
    this.shape = shape;
    this.tuples = tuples;
    this.lists = lists;
  }

  /**
   * An empty table of {@code shape} over payloads of {@code payloadLayouts}, every buffer's first
   * allocation holding {@code initialRows} rows; a failure closes what was created.
   */
  public static FactorizedTable create(
      Shape shape,
      List<VectorLayout> payloadLayouts,
      MemoryGovernor governor,
      MemoryScope scope,
      long initialRows) {
    return create(shape, payloadLayouts, governor, scope, initialRows, false);
  }

  /**
   * As {@link #create(Shape, List, MemoryGovernor, MemoryScope, long)}; with {@code spillable},
   * every buffer packs Booleans into bits, so the table can be written to a spill file.
   */
  public static FactorizedTable create(
      Shape shape,
      List<VectorLayout> payloadLayouts,
      MemoryGovernor governor,
      MemoryScope scope,
      long initialRows,
      boolean spillable) {
    RowBuffer[] lists = new RowBuffer[shape.listGroups()];
    RowBuffer tuples = null;
    try {
      tuples = buffer(shape.tupleLayouts(payloadLayouts), governor, scope, initialRows, spillable);
      for (int g = 0; g < lists.length; g++) {
        lists[g] =
            buffer(shape.listLayouts(payloadLayouts, g), governor, scope, initialRows, spillable);
      }
      return new FactorizedTable(shape, tuples, lists);
    } catch (RuntimeException | Error failure) {
      RuntimeException closeFailure = tuples == null ? null : Cleanup.close(tuples, null);
      for (RowBuffer list : lists) {
        if (list != null) {
          closeFailure = Cleanup.close(list, closeFailure);
        }
      }
      if (closeFailure != null) {
        failure.addSuppressed(closeFailure);
      }
      throw failure;
    }
  }

  /**
   * Whether every buffer of a table of {@code shape} over {@code payloadLayouts} grows by its rows
   * alone: no string or nested column, whose bytes the rows do not bound.
   */
  static boolean growsByRows(Shape shape, List<VectorLayout> payloadLayouts) {
    if (!fixedWidthOnly(shape.tupleLayouts(payloadLayouts))) {
      return false;
    }
    for (int g = 0; g < shape.listGroups(); g++) {
      if (!fixedWidthOnly(shape.listLayouts(payloadLayouts, g))) {
        return false;
      }
    }
    return true;
  }

  private static boolean fixedWidthOnly(List<VectorLayout> layouts) {
    for (VectorLayout layout : layouts) {
      switch (layout.form()) {
        case FIXED_WIDTH, BOOLEAN, INTERNAL_ID -> {}
        case UTF8, LIST, FIXED_LIST, STRUCT, DENSE_UNION, UNSUPPORTED -> {
          return false;
        }
      }
    }
    return true;
  }

  private static RowBuffer buffer(
      List<VectorLayout> layouts,
      MemoryGovernor governor,
      MemoryScope scope,
      long initialRows,
      boolean spillable) {
    return spillable
        ? RowBuffer.forSpillableAccumulate(layouts, governor, scope, initialRows)
        : new RowBuffer(layouts, governor, scope, initialRows);
  }

  /** A table over buffers read back from a spill file; it takes them over. */
  static FactorizedTable restored(Shape shape, RowBuffer tuples, RowBuffer[] lists) {
    if (lists.length != shape.listGroups()) {
      throw new IllegalArgumentException("one list buffer per list group");
    }
    return new FactorizedTable(shape, tuples, lists.clone());
  }

  Shape shape() {
    return shape;
  }

  /** The governed bytes of every buffer of the table. */
  long allocatedBytes() {
    long total = tuples.allocatedBytes();
    for (RowBuffer list : lists) {
      total += list.allocatedBytes();
    }
    return total;
  }

  /** The tuple buffer: one row per stored tuple. */
  public RowBuffer tuples() {
    return tuples;
  }

  /** List group {@code group}'s buffer. */
  public RowBuffer list(int group) {
    return lists[group];
  }

  /** The first row of tuple {@code tuple}'s list in group {@code group}. */
  long listStart(long tuple, int group) {
    return tuples.values(shape.startColumn(group)).get(NativeLayouts.LE_LONG, tuple * Long.BYTES);
  }

  /** The rows of tuple {@code tuple}'s list in group {@code group}. */
  int listRows(long tuple, int group) {
    return (int)
        tuples.values(shape.countColumn(group)).get(NativeLayouts.LE_LONG, tuple * Long.BYTES);
  }

  /** Bytes appended or read back, over every buffer, since creation. */
  public long copiedBytes() {
    long copied = tuples.copiedBytes();
    for (RowBuffer list : lists) {
      copied += list.copiedBytes();
    }
    return copied;
  }

  /** Records the appended bytes the buffers still hold back; see {@link RowBuffer#flushCopies}. */
  public void flushCopies() {
    tuples.flushCopies();
    for (RowBuffer list : lists) {
      list.flushCopies();
    }
  }

  public MemoryScope scope() {
    return tuples.scope();
  }

  @Override
  public void close() {
    RuntimeException failure = Cleanup.close(tuples, null);
    for (RowBuffer list : lists) {
      failure = Cleanup.close(list, failure);
    }
    if (failure != null) {
      throw failure;
    }
  }
}
