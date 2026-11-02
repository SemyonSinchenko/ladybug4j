package io.github.semyonsinchenko.ladybug4j.spike.exec;

import java.lang.foreign.MemorySegment;

/**
 * One batch: columns by stage column number, the row count, and its selection. A {@link
 * Stage.Driver#CSR} batch also carries the CSR offsets ({@code INT64}, one per node plus one,
 * indexed by node ID); its inner columns are edge columns. A {@link Stage.Driver#PROBE} batch
 * carries an open-addressing hash table ({@code INT64} keys, {@link #EMPTY_KEY} for a free slot,
 * and the build row of each key); its inner columns are build-side columns indexed by build row.
 */
public final class Batch {
  public static final long EMPTY_KEY = Long.MIN_VALUE;

  final Column[] columns;
  final int rowCount;
  final Selection selection;
  MemorySegment csrOffsets;
  MemorySegment hashKeys;
  MemorySegment hashRows;
  long hashMask;

  public Batch(Column[] columns, int rowCount, Selection selection) {
    this.columns = columns;
    this.rowCount = rowCount;
    this.selection = selection;
  }

  public Batch withCsr(MemorySegment offsets) {
    this.csrOffsets = offsets;
    return this;
  }

  public Batch withHashTable(MemorySegment keys, MemorySegment rows, long mask) {
    this.hashKeys = keys;
    this.hashRows = rows;
    this.hashMask = mask;
    return this;
  }

  public int rowCount() {
    return rowCount;
  }

  public Selection selection() {
    return selection;
  }

  public Column column(int index) {
    return columns[index];
  }
}
