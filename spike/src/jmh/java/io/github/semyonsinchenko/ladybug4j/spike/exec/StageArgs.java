package io.github.semyonsinchenko.ladybug4j.spike.exec;

import java.lang.foreign.MemorySegment;

/**
 * The per-batch arguments of a generated stage, filled into reused arrays by its evaluator before
 * each call. A generated method copies what it uses into locals once, then loops; it never stores
 * any of it. Public only because generated classes live in another package.
 */
public final class StageArgs {
  public final MemorySegment[] data;
  public final MemorySegment[] validity;
  public final long[] rowOffset;
  public final long[] constants;
  public final int[] errorRow;
  public boolean noNulls;
  public int rowCount;
  public int selKind;
  public int selCount;
  public int[] selPositions;
  public long[] selWords;
  public int[] outPositions;
  public MemorySegment outData;
  public MemorySegment outValidity;
  public long outOffset;
  public MemorySegment csrOffsets;
  public MemorySegment hashKeys;
  public MemorySegment hashRows;
  public long hashMask;

  StageArgs(int columnCount, long[] constants, int nodeCount) {
    this.data = new MemorySegment[columnCount];
    this.validity = new MemorySegment[columnCount];
    this.rowOffset = new long[columnCount];
    this.constants = constants;
    this.errorRow = new int[nodeCount];
  }
}
