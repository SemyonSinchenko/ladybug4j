package io.github.semyonsinchenko.ladybug4j.processor.sort;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryOwner;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillBatch;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillException;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillReader;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillSchema;
import io.github.semyonsinchenko.ladybug4j.common.spill.SpillVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.ScratchBuffers;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.result.RowBuffer;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;

/**
 * One worker's sorted run of an order-by: the rows the sink appended, and, once {@link #sort
 * sorted}, their order.
 *
 * <ul>
 *   <li>{@link #payloads}: one row per stored row, the payload columns of the flat part in the
 *       {@link RowBuffer#forHashTable} layout;
 *   <li>{@link #lists}: per unflat payload group, its columns for every row's selected tuples, with
 *       an int64 offsets column of {@code rows + 1} entries, the Arrow {@code large_list} offsets;
 *   <li>the int64 weight column: the multiplicity of the row's input batch;
 *   <li>the key-record column: one {@link OrderKeys} record per row, whose suffix is the row number
 *       in the other columns.
 * </ul>
 *
 * Sorting moves records only; every other column stays in append order. Every buffer is leased
 * through {@link ScratchBuffers} from the query governor in {@code scope}; the record, weight, and
 * offsets columns double, and the row buffers grow geometrically. A sorted run is not appended to
 * again except after a top-k {@link #compact}, which builds a fresh run.
 *
 * <p>Lifetime: written by one worker, published at its sink's combine, then read by the result
 * scan, which closes it when its rows are merged ({@code EXECUTION_GLOBAL}); its scope closes with
 * it.
 */
public final class SortRun implements AutoCloseable {

  /** One growable governed buffer and its lease. */
  private static final class Column {
    MemoryOwner owner;
    BufferLease lease;
    MemorySegment segment;

    long size() {
      return segment == null ? 0 : segment.byteSize();
    }
  }

  private final OrderKeys keys;
  private final MemoryGovernor governor;
  private final MemoryScope scope;
  // The rows of the first allocation of every column: the execution's vector capacity.
  private final int initialRows;
  public final RowBuffer payloads;
  final RowBuffer[] lists;
  private final List<VectorLayout> payloadLayouts;
  private final List<List<VectorLayout>> listLayouts;
  private final Column records = new Column();
  private final Column weights = new Column();
  private final Column[] listOffsets;
  private final Column scratch = new Column();
  private long[] listIndexScratch = new long[0];
  private long rows;
  private long capacity;
  private boolean sorted;
  private boolean closed;

  /**
   * @param scope the run's own scope, closed with it
   * @param initialRows the rows of the first allocation of every column, the vector capacity
   */
  public SortRun(
      OrderKeys keys,
      List<VectorLayout> payloadLayouts,
      List<List<VectorLayout>> listLayouts,
      MemoryGovernor governor,
      MemoryScope scope,
      int initialRows) {
    this.keys = keys;
    this.governor = governor;
    this.scope = scope;
    this.initialRows = initialRows;
    this.payloadLayouts = List.copyOf(payloadLayouts);
    this.listLayouts = List.copyOf(listLayouts);
    this.lists = new RowBuffer[listLayouts.size()];
    this.listOffsets = new Column[listLayouts.size()];
    RowBuffer created = null;
    try {
      created = RowBuffer.forHashTable(payloadLayouts, governor, scope, initialRows);
      for (int g = 0; g < lists.length; g++) {
        lists[g] = RowBuffer.forHashTable(listLayouts.get(g), governor, scope, initialRows);
        listOffsets[g] = new Column();
      }
    } catch (RuntimeException | Error failure) {
      RuntimeException cleanup = Cleanup.close(created, null);
      for (RowBuffer list : lists) {
        cleanup = Cleanup.close(list, cleanup);
      }
      cleanup = Cleanup.close(scope, cleanup);
      if (cleanup != null) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
    this.payloads = created;
  }

  /** A run over already restored payload and list buffers, which it takes over. */
  private SortRun(
      OrderKeys keys,
      List<VectorLayout> payloadLayouts,
      List<List<VectorLayout>> listLayouts,
      MemoryGovernor governor,
      MemoryScope scope,
      int initialRows,
      RowBuffer payloads,
      RowBuffer[] lists) {
    this.keys = keys;
    this.governor = governor;
    this.scope = scope;
    this.initialRows = initialRows;
    this.payloadLayouts = List.copyOf(payloadLayouts);
    this.listLayouts = List.copyOf(listLayouts);
    this.payloads = payloads;
    this.lists = lists.clone();
    this.listOffsets = new Column[lists.length];
    for (int g = 0; g < lists.length; g++) {
      listOffsets[g] = new Column();
    }
  }

  OrderKeys keys() {
    return keys;
  }

  public long rows() {
    return rows;
  }

  /** The rows the record, weight and offsets columns hold without growing. */
  long capacity() {
    return capacity;
  }

  /** The record column; valid until the next {@link #reserve}. */
  public MemorySegment records() {
    return records.segment == null ? MemorySegment.NULL : records.segment;
  }

  /**
   * Makes room for {@code count} more rows in the record, weight, and offsets columns and returns
   * the record column, whose records {@code [rows(), rows() + count)} the caller then encodes.
   */
  public MemorySegment reserve(int count) {
    requireOpen();
    long needed = MemorySizes.checkedAdd(rows, count);
    if (needed > capacity) {
      long next = Math.max(initialRows, capacity);
      while (next < needed) {
        next = MemorySizes.checkedMultiply(next, 2);
      }
      grow(
          records,
          MemorySizes.checkedMultiply(next, keys.recordBytes()),
          rows * keys.recordBytes());
      grow(weights, MemorySizes.checkedMultiply(next, Long.BYTES), rows * Long.BYTES);
      long offsetBytes = MemorySizes.checkedMultiply(MemorySizes.checkedAdd(next, 1), Long.BYTES);
      for (Column offsets : listOffsets) {
        grow(offsets, offsetBytes, (rows + 1) * Long.BYTES);
      }
      capacity = next;
    }
    sorted = false;
    return records.segment;
  }

  /**
   * Publishes the {@code count} rows whose records, payloads, and list tuples were written: sets
   * their row numbers and weights and, for a run with lists, which takes one row per batch, the
   * lists' end offsets.
   */
  public void commit(int count, long weight) {
    if (lists.length > 0 && count > 1) {
      throw new IllegalStateException("a run with unflat payload groups appends one row a batch");
    }
    MemorySegment recordColumn = records.segment;
    MemorySegment weightColumn = weights.segment;
    for (int i = 0; i < count; i++) {
      long row = rows + i;
      keys.setRowNumber(recordColumn, row, row);
      weightColumn.set(NativeLayouts.LE_LONG, row << 3, weight);
    }
    for (int g = 0; g < lists.length && count == 1; g++) {
      listOffsets[g].segment.set(NativeLayouts.LE_LONG, (rows + 1) << 3, lists[g].rows());
    }
    rows += count;
    if (payloads.rows() != rows) {
      throw new IllegalStateException(
          "payload rows " + payloads.rows() + " differ from records " + rows);
    }
  }

  /** The weight of the row with row number {@code row}. */
  long weight(long row) {
    return weights.segment.get(NativeLayouts.LE_LONG, row << 3);
  }

  /** The first tuple of list group {@code group} of the row with row number {@code row}. */
  long listStart(int group, long row) {
    return listOffsets[group].segment.get(NativeLayouts.LE_LONG, row << 3);
  }

  /** The tuple count of list group {@code group} of the row with row number {@code row}. */
  int listCount(int group, long row) {
    MemorySegment offsets = listOffsets[group].segment;
    return (int)
        (offsets.get(NativeLayouts.LE_LONG, (row + 1) << 3)
            - offsets.get(NativeLayouts.LE_LONG, row << 3));
  }

  /**
   * One publication retain of the weight column, taken from its lease, for writing it as an Arrow
   * buffer; {@code null} before the first row.
   */
  public PublicationRetain retainWeights() {
    return weights.lease == null ? null : weights.lease.retainForPublication();
  }

  /**
   * Sorts the records, checking {@code cancellation} once per radix pass and per tie range work
   * unit.
   */
  public void sort(Runnable cancellation) {
    requireOpen();
    if (!sorted && rows > 1) {
      if (rows > RunSort.INSERTION_ROWS) {
        grow(scratch, Math.max(scratch.size(), rows * keys.recordBytes()), 0);
      } else if (scratch.segment == null) {
        grow(scratch, keys.recordBytes(), 0);
      }
      RunSort.sort(this, records.segment, scratch.segment, cancellation);
    }
    sorted = true;
  }

  /**
   * A fresh run holding this sorted run's first {@code k} rows in sorted order, numbered {@code 0}
   * to {@code k - 1}, in {@code target}; this run is left unchanged for its caller to close.
   */
  public SortRun compact(long k, MemoryScope target, long[] rowScratch) {
    return compactRange(0, Math.min(k, rows), target, rowScratch);
  }

  /**
   * This sorted run's first {@code k} rows (all of them when it has fewer) in sorted order as
   * blocks of at most {@code blockRows} rows, each a fresh physically sorted run in a scope from
   * {@code scopes}; this run is left unchanged for its caller to close. On failure no block stays
   * open.
   */
  List<SortRun> compactBlocks(
      long k, int blockRows, java.util.function.Supplier<MemoryScope> scopes, long[] rowScratch) {
    List<SortRun> blocks = new java.util.ArrayList<>();
    long kept = Math.min(k, rows);
    try {
      for (long first = 0; first < kept; first += blockRows) {
        blocks.add(
            compactRange(first, Math.min(blockRows, kept - first), scopes.get(), rowScratch));
      }
      return blocks;
    } catch (RuntimeException | Error failure) {
      RuntimeException cleanup = null;
      for (SortRun block : blocks) {
        cleanup = Cleanup.close(block, cleanup);
      }
      if (cleanup != null) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
  }

  /**
   * A fresh run holding this sorted run's rows {@code [from, from + kept)} of its sorted order,
   * numbered {@code 0} to {@code kept - 1}, in {@code target}.
   */
  private SortRun compactRange(long from, long kept, MemoryScope target, long[] rowScratch) {
    if (!sorted) {
      throw new IllegalStateException("compacting an unsorted run");
    }
    SortRun fresh = new SortRun(keys, payloadLayouts, listLayouts, governor, target, initialRows);
    try {
      int batch = rowScratch.length;
      for (long done = 0; done < kept; done += batch) {
        long first = from + done;
        int count = (int) Math.min(batch, kept - done);
        MemorySegment out = fresh.reserve(count);
        long base = fresh.rows;
        for (int i = 0; i < count; i++) {
          rowScratch[i] = keys.rowNumber(records.segment, first + i);
        }
        MemorySegment.copy(
            records.segment,
            first * keys.recordBytes(),
            out,
            base * keys.recordBytes(),
            (long) count * keys.recordBytes());
        governor.metrics().recordCompaction(0, (long) count * keys.recordBytes());
        fresh.payloads.appendRows(payloads, rowScratch, count);
        if (lists.length == 0) {
          for (int i = 0; i < count; i++) {
            fresh.weights.segment.set(
                NativeLayouts.LE_LONG, (base + i) << 3, weight(rowScratch[i]));
          }
          for (int i = 0; i < count; i++) {
            keys.setRowNumber(out, base + i, base + i);
          }
          fresh.rows += count;
          continue;
        }
        for (int i = 0; i < count; i++) {
          long row = rowScratch[i];
          long newRow = fresh.rows;
          for (int g = 0; g < lists.length; g++) {
            fresh.appendListRange(g, lists[g], listStart(g, row), listCount(g, row));
          }
          keys.setRowNumber(out, newRow, newRow);
          fresh.weights.segment.set(NativeLayouts.LE_LONG, newRow << 3, weight(row));
          for (int g = 0; g < lists.length; g++) {
            fresh.listOffsets[g].segment.set(
                NativeLayouts.LE_LONG, (newRow + 1) << 3, fresh.lists[g].rows());
          }
          fresh.rows++;
        }
      }
      fresh.sorted = true;
      return fresh;
    } catch (RuntimeException | Error failure) {
      RuntimeException cleanup = Cleanup.close(fresh, null);
      if (cleanup != null) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
  }

  /**
   * Appends the row at record {@code record} of {@code source}'s sorted order as this run's next
   * row, in order: a merge pass's output block. {@code scratch} holds at least one entry.
   */
  void appendRecord(SortRun source, long record, long[] scratch) {
    long row = keys.rowNumber(source.records.segment, record);
    MemorySegment out = reserve(1);
    long base = rows;
    MemorySegment.copy(
        source.records.segment,
        record * keys.recordBytes(),
        out,
        base * keys.recordBytes(),
        keys.recordBytes());
    scratch[0] = row;
    payloads.appendRows(source.payloads, scratch, 1);
    for (int g = 0; g < lists.length; g++) {
      appendListRange(g, source.lists[g], source.listStart(g, row), source.listCount(g, row));
    }
    keys.setRowNumber(out, base, base);
    weights.segment.set(NativeLayouts.LE_LONG, base << 3, source.weight(row));
    for (int g = 0; g < lists.length; g++) {
      listOffsets[g].segment.set(NativeLayouts.LE_LONG, (base + 1) << 3, lists[g].rows());
    }
    rows++;
    sorted = true;
  }

  private void appendListRange(int group, RowBuffer source, long start, int count) {
    if (count == 0) {
      return;
    }
    long[] indexes = listIndexes(count);
    for (int i = 0; i < count; i++) {
      indexes[i] = start + i;
    }
    lists[group].appendRows(source, indexes, count);
  }

  private long[] listIndexes(int count) {
    if (listIndexScratch.length < count) {
      listIndexScratch = new long[Math.max(count, initialRows)];
    }
    return listIndexScratch;
  }

  /**
   * The schema of a sort block in a spill file: its key records as fixed binary, its weights, its
   * payload columns in the row-buffer spill form, and each unflat payload group as a {@code
   * large_list} over the block's list offsets whose item is a struct of the group's columns.
   */
  static SpillSchema spillSchema(
      OrderKeys keys, List<VectorLayout> payloadLayouts, List<List<VectorLayout>> listLayouts) {
    SpillSchema.Builder schema =
        SpillSchema.builder()
            .fixed("records", keys.recordBytes(), false)
            .fixed("weights", Long.BYTES, false);
    RowBuffer.addSpillFields(schema, "p", payloadLayouts, null);
    for (int g = 0; g < listLayouts.size(); g++) {
      SpillSchema.Builder group = SpillSchema.builder();
      RowBuffer.addSpillFields(group, "c", listLayouts.get(g), null);
      schema.largeListOfStruct("l" + g, group.build());
    }
    return schema.build();
  }

  /**
   * The record batch of this physically sorted block (its row numbers are its record order) in
   * {@link #spillSchema}; every buffer is a slice of the block's own segments.
   */
  SpillBatch describe() {
    List<SpillBatch.FieldNode> nodes = new ArrayList<>();
    List<MemorySegment> buffers = new ArrayList<>();
    nodes.add(new SpillBatch.FieldNode(rows, 0));
    buffers.add(MemorySegment.NULL);
    buffers.add(records.segment.asSlice(0, rows * keys.recordBytes()));
    nodes.add(new SpillBatch.FieldNode(rows, 0));
    buffers.add(MemorySegment.NULL);
    buffers.add(weights.segment.asSlice(0, rows << 3));
    payloads.describe(nodes, buffers);
    for (int g = 0; g < lists.length; g++) {
      nodes.add(new SpillBatch.FieldNode(rows, 0));
      buffers.add(MemorySegment.NULL);
      buffers.add(listOffsets[g].segment.asSlice(0, (rows + 1) << 3));
      nodes.add(new SpillBatch.FieldNode(lists[g].rows(), 0));
      buffers.add(MemorySegment.NULL);
      lists[g].describe(nodes, buffers);
    }
    return new SpillBatch(rows, nodes, buffers);
  }

  /**
   * A block restored from {@code batch}, written by {@link #describe}, into spillable owners leased
   * from {@code governor} in {@code scope}, which the block closes with itself.
   *
   * @throws SpillException if the batch does not hold the block's columns
   */
  static SortRun restore(
      OrderKeys keys,
      List<VectorLayout> payloadLayouts,
      List<List<VectorLayout>> listLayouts,
      MemoryGovernor governor,
      MemoryScope scope,
      int initialRows,
      SpillReader.Batch batch) {
    long rows = batch.rows();
    SpillVectors.BatchCursor cursor = new SpillVectors.BatchCursor("sort block", batch);
    RowBuffer payloads = null;
    RowBuffer[] lists = new RowBuffer[listLayouts.size()];
    SortRun block = null;
    try {
      cursor.node(rows);
      cursor.buffer();
      MemorySegment records = cursor.buffer().asSlice(0, rows * keys.recordBytes());
      cursor.node(rows);
      cursor.buffer();
      MemorySegment weights = cursor.buffer().asSlice(0, rows << 3);
      payloads = RowBuffer.restore(payloadLayouts, rows, cursor, governor, scope);
      MemorySegment[] offsets = new MemorySegment[lists.length];
      for (int g = 0; g < lists.length; g++) {
        cursor.node(rows);
        cursor.buffer();
        offsets[g] = cursor.buffer().asSlice(0, (rows + 1) << 3);
        long tuples = offsets[g].get(NativeLayouts.LE_LONG, rows << 3);
        cursor.node(tuples);
        cursor.buffer();
        lists[g] = RowBuffer.restore(listLayouts.get(g), tuples, cursor, governor, scope);
      }
      if (!cursor.atEnd()) {
        throw new SpillException("a spilled sort block has more fields than its schema");
      }
      block =
          new SortRun(
              keys, payloadLayouts, listLayouts, governor, scope, initialRows, payloads, lists);
      payloads = null;
      java.util.Arrays.fill(lists, null);
      own(block.records, SpillVectors.copy(records, governor, scope));
      own(block.weights, SpillVectors.copy(weights, governor, scope));
      for (int g = 0; g < offsets.length; g++) {
        own(block.listOffsets[g], SpillVectors.copy(offsets[g], governor, scope));
      }
      block.rows = rows;
      block.capacity = rows;
      block.sorted = true;
      return block;
    } catch (RuntimeException | Error failure) {
      RuntimeException cleanup = Cleanup.close(block, null);
      cleanup = Cleanup.close(payloads, cleanup);
      for (RowBuffer list : lists) {
        cleanup = Cleanup.close(list, cleanup);
      }
      if (block == null) {
        cleanup = Cleanup.close(scope, cleanup);
      }
      if (cleanup != null) {
        failure.addSuppressed(cleanup);
      }
      if (failure instanceof IndexOutOfBoundsException malformed) {
        throw new SpillException("a spilled sort block is malformed: " + malformed, malformed);
      }
      throw failure;
    }
  }

  private static void own(Column column, MemoryOwner owner) {
    BufferLease lease;
    try {
      lease = owner.lease();
    } catch (RuntimeException | Error failure) {
      owner.close();
      throw failure;
    }
    column.owner = owner;
    column.lease = lease;
    column.segment = lease.segment();
  }

  /** The native bytes of every column, scratch included. */
  long allocatedBytes() {
    long total = records.size() + weights.size() + scratch.size() + payloads.allocatedBytes();
    for (int g = 0; g < lists.length; g++) {
      total += listOffsets[g].size() + lists[g].allocatedBytes();
    }
    return total;
  }

  /** Releases the sort scratch, which a sealed run no longer needs. */
  public void releaseScratch() {
    release(scratch);
  }

  /**
   * Replaces {@code column} with a zeroed buffer of at least {@code bytes}, carrying {@code used}
   * bytes over, unless it is large enough. The request is rounded to the capacity the allocator
   * hands out, which the governor reserves anyway; record widths are not powers of two.
   */
  private void grow(Column column, long bytes, long used) {
    if (column.segment != null && bytes <= column.segment.byteSize()) {
      return;
    }
    long rounded = MemorySizes.roundedAllocationBytes(bytes);
    ScratchBuffers.Allocation allocation =
        column.segment == null
            ? ScratchBuffers.allocate(rounded, governor, scope)
            : ScratchBuffers.allocateGrown(rounded, governor, scope);
    MemoryOwner owner = allocation.owner();
    BufferLease lease = allocation.lease();
    MemorySegment segment = lease.segment();
    if (column.segment != null && used > 0) {
      MemorySegment.copy(column.segment, 0, segment, 0, used);
      governor.metrics().recordCopy(CopyReason.GROW, used);
    }
    release(column);
    column.owner = owner;
    column.lease = lease;
    column.segment = segment;
  }

  private static void release(Column column) {
    if (column.lease != null) {
      column.lease.close();
    }
    if (column.owner != null) {
      column.owner.close();
    }
    column.lease = null;
    column.owner = null;
    column.segment = null;
  }

  private void requireOpen() {
    if (closed) {
      throw new IllegalStateException("sort run is closed");
    }
  }

  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    release(records);
    release(weights);
    release(scratch);
    for (Column offsets : listOffsets) {
      if (offsets != null) {
        release(offsets);
      }
    }
    RuntimeException failure = Cleanup.close(payloads, null);
    for (RowBuffer list : lists) {
      failure = Cleanup.close(list, failure);
    }
    failure = Cleanup.close(scope, failure);
    if (failure != null) {
      throw failure;
    }
  }
}
