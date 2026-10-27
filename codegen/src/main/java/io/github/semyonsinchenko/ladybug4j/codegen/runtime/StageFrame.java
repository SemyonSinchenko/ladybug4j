package io.github.semyonsinchenko.ladybug4j.codegen.runtime;

import java.lang.foreign.MemorySegment;

/**
 * The per-worker frame a generated stage evaluates one batch over. The worker's region state
 * refreshes it once per batch from validated batch views and owns everything it exposes; the
 * generated stage reads it into final locals at the start of each run and borrows it for the call.
 *
 * <p>Per input column {@code i}: the component segments, buffer base, may-have-nulls flag, and for
 * a flat input its selected row. Per row domain {@code d}: the working mask words (bit {@code p} is
 * position {@code p}, refined in place by filters), the loop end (the last selected position plus
 * one), and whether the batch takes the dense vector path. Stage-owned scratch columns, projected
 * outputs at base 0, flat batch values, and per-step results complete it. Every array is allocated
 * once at construction; refreshing allocates nothing.
 *
 * <p>UTF-8 constants are worker-owned native copies of the statement's constant slots, made once
 * when the state is created. A heap constant compared with a native column would make the shared
 * Vector API load sites see two segment implementations, and C2 then falls back to allocating per
 * row.
 *
 * <p>The public signatures use only types a generated class may see: segments, primitives, and
 * arrays of them.
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}); segments are valid for one batch only and must
 * never be kept beyond it.
 */
public final class StageFrame {

  private static final MemorySegment EMPTY = MemorySegment.ofArray(new byte[0]);

  public final MemorySegment[] data;
  public final MemorySegment[] validity;
  public final MemorySegment[] offsets;
  public final MemorySegment[] tableIds;
  public final MemorySegment[] idOffsets;
  public final int[] base;
  public final boolean[] mayHaveNulls;
  public final int[] flatRow;

  public final long[][] mask;
  public final int[] end;
  public final boolean[] dense;

  /** Scratch values: Boolean value words, or {@code INT32} values; validity words beside them. */
  public final MemorySegment[] scratchValues;

  public final MemorySegment[] scratchValidity;

  /** Output values and validity at base 0; {@link #outNulls} reports a written null. */
  public final MemorySegment[] outValues;

  public final MemorySegment[] outValidity;
  public final boolean[] outNulls;

  /** Flat node values: Boolean as 0 or 1, integers sign-extended. */
  public final long[] batchValue;

  public final boolean[] batchValid;

  /** The surviving rows of each filter step's domain after the step. */
  public final long[] stepSelected;

  /** Per constant slot: the native copy of a non-null UTF-8 constant, else an empty segment. */
  public final MemorySegment[] utf8;

  /** Per string-template node: whether this batch takes the vector path, and rows evaluated. */
  public final boolean[] stringVector;

  public final long[] stringRows;

  /** The filter step that left no row, or -1. */
  public int droppedStep;

  /** The step of the fallible run that is evaluating, for error attribution. */
  public int failingStep;

  /** Rows evaluated in scalar islands this batch. */
  public long islandRows;

  /**
   * A frame for {@code inputs} columns, {@code domains} row domains of {@code words} mask words,
   * and the given numbers of scratch columns, outputs, flat values, steps, string nodes, and
   * constant slots.
   */
  public StageFrame(
      int inputs,
      int domains,
      int words,
      int scratch,
      int outputs,
      int batchValues,
      int steps,
      int strings,
      int slots) {
    data = segments(inputs);
    validity = segments(inputs);
    offsets = segments(inputs);
    tableIds = segments(inputs);
    idOffsets = segments(inputs);
    base = new int[inputs];
    mayHaveNulls = new boolean[inputs];
    flatRow = new int[inputs];
    mask = new long[domains][words];
    end = new int[domains];
    dense = new boolean[domains];
    scratchValues = segments(scratch);
    scratchValidity = segments(scratch);
    outValues = segments(outputs);
    outValidity = segments(outputs);
    outNulls = new boolean[outputs];
    batchValue = new long[batchValues];
    batchValid = new boolean[batchValues];
    stepSelected = new long[steps];
    utf8 = segments(slots);
    stringVector = new boolean[strings];
    stringRows = new long[strings];
    droppedStep = -1;
    failingStep = -1;
  }

  /** Clears the per-batch results before a call. */
  public void resetResults() {
    droppedStep = -1;
    failingStep = -1;
    islandRows = 0;
    for (int i = 0; i < stepSelected.length; i++) {
      stepSelected[i] = 0;
    }
    for (int i = 0; i < outNulls.length; i++) {
      outNulls[i] = false;
    }
    for (int i = 0; i < stringRows.length; i++) {
      stringRows[i] = 0;
    }
  }

  /** Drops every segment reference, so a closed state keeps no view of released buffers. */
  public void clear() {
    clear(data);
    clear(validity);
    clear(offsets);
    clear(tableIds);
    clear(idOffsets);
    clear(scratchValues);
    clear(scratchValidity);
    clear(outValues);
    clear(outValidity);
    clear(utf8);
  }

  private static MemorySegment[] segments(int count) {
    MemorySegment[] segments = new MemorySegment[count];
    clear(segments);
    return segments;
  }

  private static void clear(MemorySegment[] segments) {
    for (int i = 0; i < segments.length; i++) {
      segments[i] = EMPTY;
    }
  }
}
