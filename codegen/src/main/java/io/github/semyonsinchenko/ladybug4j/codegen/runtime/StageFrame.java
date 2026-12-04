package io.github.semyonsinchenko.ladybug4j.codegen.runtime;

import io.github.semyonsinchenko.ladybug4j.function.kernel.ErrorSink;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;

/**
 * The per-worker frame a generated stage evaluates one batch over. The worker's region state
 * refreshes it once per batch from validated batch views and owns everything it exposes; the
 * generated stage reads it into final locals at the start of each run and borrows it for the call.
 *
 * <p>Per input column {@code i}: the component segments, buffer base, may-have-nulls flag, and for
 * a flat input its selected row. Per row domain {@code d}: the working mask words (bit {@code p} is
 * position {@code p}, refined in place by filters), the loop end (the last selected position plus
 * one), and for an {@code ALL} selection its start. Stage-owned scratch columns, projected outputs
 * at base 0, flat batch values, and per-step results complete it. Every array is allocated once at
 * construction; refreshing allocates nothing.
 *
 * <p>The deferred first-error protocol uses one slot per fallible node, in node order: {@link
 * #errorRow} is the lowest failing row or -1, {@link #errorFailure} the native failure recorded
 * there, and {@link #failedNode} the lowest-numbered failing node or -1. {@link #errors} is the one
 * reused error sink. The region state raises the recorded error after the stage returns.
 *
 * <p>UTF-8 constants are worker-owned native copies of the statement's constant slots, made once
 * when the state is created, so generated string reads never see a heap segment.
 *
 * <p>The public signatures use only types a generated class may see: segments, primitives, and
 * arrays of them.
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}); segments are valid for one batch only and must
 * never be kept beyond it.
 */
public final class StageFrame {

  /** Unbound segments: the native zero-length segment, so stages see only native segments. */
  private static final MemorySegment EMPTY = MemorySegment.NULL;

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

  /**
   * Per row domain: whether the selection is {@code ALL}, so every position from {@link #start} to
   * {@link #end} is selected, and the first selected position; generated rows loops choose their
   * counted form from it once per batch. For an {@code ALL} domain the caller need not fill {@link
   * #mask}: the domain's first rows run derives each word from {@code start} and {@code end} and
   * writes every word back, which later runs and the caller then read.
   */
  public final boolean[] allSelected;

  public final int[] start;

  /** Scratch values: Boolean value words, or {@code INT32} values; validity words beside them. */
  public final MemorySegment[] scratchValues;

  public final MemorySegment[] scratchValidity;

  /** Output values and validity at base 0; {@link #outNulls} reports a written null. */
  public final MemorySegment[] outValues;

  public final MemorySegment[] outValidity;
  public final boolean[] outNulls;

  /** Flat node values: Boolean as 0 or 1, integers sign-extended. */
  public final long[] batchValue;

  /** The high word of a two-word flat node value; unused for the others. */
  public final long[] batchHigh;

  public final boolean[] batchValid;

  /** The surviving rows of each filter step's domain after the step. */
  public final long[] stepSelected;

  /** Per constant slot: the native copy of a non-null UTF-8 constant, else an empty segment. */
  public final MemorySegment[] utf8;

  /** The deferred first error per fallible node, in node order: -1 when none. */
  public final int[] errorRow;

  /** The native failure per fallible node, or {@code null}. */
  public final FunctionValueException[] errorFailure;

  /** The lowest-numbered failing fallible node, or -1. */
  public int failedNode;

  /** The reused error sink of this worker. */
  public final ErrorSink errors = new ErrorSink();

  /** The filter step that left no row, or -1. */
  public int droppedStep;

  /**
   * Rows the compare-to-bitmask flavor evaluated since the region last reported them (change
   * 151.3); the generated region state adds them to the profile and resets the count.
   */
  public long flavorRows;

  /**
   * A frame for {@code inputs} columns, {@code domains} row domains of {@code words} mask words,
   * the given numbers of scratch columns, outputs, flat values, steps, fallible nodes, and constant
   * slots.
   */
  public StageFrame(
      int inputs,
      int domains,
      int words,
      int scratch,
      int outputs,
      int batchValues,
      int steps,
      int fallible,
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
    allSelected = new boolean[domains];
    start = new int[domains];
    scratchValues = segments(scratch);
    scratchValidity = segments(scratch);
    outValues = segments(outputs);
    outValidity = segments(outputs);
    outNulls = new boolean[outputs];
    batchValue = new long[batchValues];
    batchHigh = new long[batchValues];
    batchValid = new boolean[batchValues];
    stepSelected = new long[steps];
    utf8 = segments(slots);
    errorRow = new int[fallible];
    errorFailure = new FunctionValueException[fallible];
    failedNode = -1;
    droppedStep = -1;
    resetErrors();
  }

  /**
   * Records a failure of fallible node slot {@code slot} at {@code row} under the deferred
   * first-error protocol: the slot keeps its lowest failing row, and {@link #failedNode} the lowest
   * failing slot. Generated stages call it only on a failure path: a region's loops, which visit
   * rows in ascending order, once the slot's row is still -1; a fused aggregate update (change
   * 136), which visits rows in state-area order, also for a row below the recorded one.
   */
  public static void recordFailure(
      StageFrame frame, int slot, int row, FunctionValueException failure) {
    if (frame.errorRow[slot] >= 0 && frame.errorRow[slot] <= row) {
      return;
    }
    frame.errorRow[slot] = row;
    frame.errorFailure[slot] = failure;
    if (frame.failedNode < 0 || slot < frame.failedNode) {
      frame.failedNode = slot;
    }
  }

  /** Clears the per-batch results before a call. */
  public void resetResults() {
    droppedStep = -1;
    for (int i = 0; i < stepSelected.length; i++) {
      stepSelected[i] = 0;
    }
    for (int i = 0; i < outNulls.length; i++) {
      outNulls[i] = false;
    }
    resetErrors();
  }

  /** Clears the deferred error state, including a sink failure left by an aborted batch. */
  public void resetErrors() {
    Arrays.fill(errorRow, -1);
    Arrays.fill(errorFailure, null);
    failedNode = -1;
    errors.takeFailure();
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
