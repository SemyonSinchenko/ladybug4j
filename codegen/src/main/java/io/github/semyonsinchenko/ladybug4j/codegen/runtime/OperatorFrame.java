package io.github.semyonsinchenko.ladybug4j.codegen.runtime;

import java.lang.foreign.MemorySegment;

/**
 * The per-worker frame a generated operator stage (change 136) evaluates one batch over. The
 * worker's operator stage adapter refreshes it once per batch from validated batch views and the
 * operator's own worker state; the generated code reads it into locals at the start of each phase
 * and borrows it for the call.
 *
 * <p>Key hashing: per key {@code k} the component segments, the buffer base, the may-have-nulls
 * flag and, for a flat key, its row ({@code -1} for an unflat key); the {@code count} tuple rows in
 * {@link #tuples}; and the hash output, a non-nullable {@code int64} column at {@link #hashBase}.
 * Every array is allocated once at construction; refreshing allocates nothing.
 *
 * <p>Aggregate update: the batch's state areas (region, start, capacity per slot), the entries
 * grouped by area ({@link #byArea}, {@link #areaEnds}, {@link #rows}, all borrowed), and per
 * aggregate its argument segments, base, may-have-nulls flag, row positions and multiplicity.
 * Overflows are recorded per aggregate as the interpreted updates would meet them - they run
 * aggregate by aggregate, area by area, sums before counts within an area - so the caller reports
 * the lowest aggregate with a recorded failure: {@link #failedArea} (or -1), whether its sum
 * ({@code 0}) or count ({@code 1}) overflowed, and for a count its two operands.
 *
 * <p>The public signatures use only types a generated class may see: segments, primitives, and
 * arrays of them.
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}); segments are valid for one batch only and must
 * never be kept beyond it.
 */
public final class OperatorFrame {

  public final MemorySegment[] keyData;
  public final MemorySegment[] keyValidity;
  public final MemorySegment[] keyOffsets;
  public final MemorySegment[] keyTableIds;
  public final MemorySegment[] keyIdOffsets;
  public final int[] keyBase;
  public final boolean[] keyMayHaveNulls;
  public final int[] keyFlat;

  /** The batch's tuple rows; replaced by the caller's array each batch, never copied. */
  public int[] tuples;

  public int count;

  /**
   * The first tuple row when the batch's tuples are the contiguous range {@code [tuplesFrom,
   * tuplesFrom + count)}, else {@code -1}: the key hash then reads rows directly, without the
   * {@link #tuples} indirection.
   */
  public int tuplesFrom = -1;

  /**
   * Top-k (change 136): per key its row positions by tuple (borrowed each batch), the run's record
   * buffer, the first record to encode, and the boundary key's byte offset for the pre-filter,
   * which compacts {@link #tuples} in place.
   */
  public final int[][] keyRows;

  public MemorySegment records = MemorySegment.NULL;
  public long first;
  public long boundaryAt;

  public MemorySegment hashData = MemorySegment.NULL;
  public int hashBase;

  public int areas;
  public int[] byArea;
  public int[] areaEnds;
  public long[] rows;
  public MemorySegment[] regions;
  public long[] bases;
  public long[] capacities;

  public final MemorySegment[] argData;
  public final MemorySegment[] argValidity;
  public final int[] argBase;
  public final boolean[] argMayHaveNulls;

  /** Per aggregate, its argument rows by tuple; borrowed from the operator each batch. */
  public final int[][] argPositions;

  public final long[] multiplicity;

  /**
   * Per aggregate, whether its argument is a factorized group outside the key group: then every
   * tuple reduces its {@link #argSelected} selected rows {@code argPositions[a]}, and {@link
   * #slots} name each tuple's state area.
   */
  public final boolean[] perTuple;

  public final int[] argSelected;
  public int[] slots;

  /**
   * The frame of the region whose fused argument nodes the update evaluates (change 136): its input
   * columns, flat values, written outputs, UTF-8 constants and deferred errors; {@code null} for an
   * update without fused arguments. Borrowed for one call.
   */
  public StageFrame expression;

  public final int[] failedArea;
  public final int[] failedKind;
  public final long[] failedCount;
  public final long[] failedAmount;

  /** A frame for {@code keys} key columns. */
  public OperatorFrame(int keys) {
    this(keys, 0);
  }

  /** A frame for {@code keys} key columns and {@code aggregates} aggregates. */
  public OperatorFrame(int keys, int aggregates) {
    this.argData = new MemorySegment[aggregates];
    this.argValidity = new MemorySegment[aggregates];
    this.argBase = new int[aggregates];
    this.argMayHaveNulls = new boolean[aggregates];
    this.argPositions = new int[aggregates][];
    this.multiplicity = new long[aggregates];
    this.perTuple = new boolean[aggregates];
    this.argSelected = new int[aggregates];
    this.failedArea = new int[aggregates];
    this.failedKind = new int[aggregates];
    this.failedCount = new long[aggregates];
    this.failedAmount = new long[aggregates];
    for (int a = 0; a < aggregates; a++) {
      argData[a] = MemorySegment.NULL;
      argValidity[a] = MemorySegment.NULL;
      argPositions[a] = new int[0];
    }
    this.keyData = new MemorySegment[keys];
    this.keyValidity = new MemorySegment[keys];
    this.keyOffsets = new MemorySegment[keys];
    this.keyTableIds = new MemorySegment[keys];
    this.keyIdOffsets = new MemorySegment[keys];
    this.keyBase = new int[keys];
    this.keyMayHaveNulls = new boolean[keys];
    this.keyFlat = new int[keys];
    this.keyRows = new int[keys][];
    for (int k = 0; k < keys; k++) {
      keyData[k] = MemorySegment.NULL;
      keyValidity[k] = MemorySegment.NULL;
      keyOffsets[k] = MemorySegment.NULL;
      keyTableIds[k] = MemorySegment.NULL;
      keyIdOffsets[k] = MemorySegment.NULL;
    }
  }

  /** Forgets every recorded failure; once before each update. */
  public void clearFailures() {
    java.util.Arrays.fill(failedArea, -1);
  }

  /**
   * Records aggregate {@code aggregate}'s sum overflow in area {@code area}: the first failure of
   * the aggregate, or one replacing a count overflow of the same area, which the interpreted sum
   * loop would have met first.
   */
  public void recordSum(int aggregate, int area) {
    int first = failedArea[aggregate];
    if (first < 0 || (first == area && failedKind[aggregate] == 1)) {
      failedArea[aggregate] = area;
      failedKind[aggregate] = 0;
    }
  }

  /**
   * Records aggregate {@code aggregate}'s count overflow of {@code valid} rows times {@code
   * multiplicity} for tuple {@code tuple}, which a reduction meets before adding its count.
   */
  public void recordMultiply(int aggregate, int tuple, long valid, long multiplicity) {
    if (failedArea[aggregate] < 0) {
      failedArea[aggregate] = tuple;
      failedKind[aggregate] = 2;
      failedCount[aggregate] = valid;
      failedAmount[aggregate] = multiplicity;
    }
  }

  /** Records aggregate {@code aggregate}'s count overflow of {@code count + amount} in an area. */
  public void recordCount(int aggregate, int area, long count, long amount) {
    if (failedArea[aggregate] < 0) {
      failedArea[aggregate] = area;
      failedKind[aggregate] = 1;
      failedCount[aggregate] = count;
      failedAmount[aggregate] = amount;
    }
  }
}
