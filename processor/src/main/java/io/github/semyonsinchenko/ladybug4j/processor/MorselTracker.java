package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.support.PlatformSupport;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import java.util.List;

/**
 * The morsel boundary hook of one worker: sources call {@link #morselClaimed} for every morsel they
 * claim and {@link #sourceExhausted} once at the end, and the task calls {@link #workerFinished}
 * when the worker's run ends normally, which closes a morsel left open by a worker that stopped
 * before its source was exhausted (a distinct cap or a limit). Each boundary closes the previous
 * morsel and commits one {@link MorselEvent} and one {@link OperatorMorselEvent} per pipeline
 * operator, built from the deltas of the worker's {@link OperatorProfile} and the morsel's {@link
 * ScanMetrics} against this tracker's scratch.
 *
 * <p>The gates are decided once, when the worker starts: with no recording enabling the morsel or
 * task-worker events, both calls return after two branches, with no field write, allocation, clock
 * read, or shared access. A recording that starts while a worker runs does not see that worker's
 * morsels. While the task-worker event is enabled, the tracker also keeps the time of the worker's
 * first claim, which ends the worker's setup.
 *
 * <p>Lifetime: one worker of one task ({@code WORKER_LOCAL}); single-threaded.
 */
public final class MorselTracker {

  private static final int PAGE_PINS = 0;
  private static final int BYTES_READ = 1;
  private static final int BYTES_DECOMPRESSED = 2;
  private static final int COPIED = 3;
  private static final CopyReason[] COPY_REASONS = CopyReason.values();

  private final boolean enabled;
  private final boolean timed;
  private boolean awaitingFirstClaim;
  private long firstClaimNanos;
  private long morselCount;
  private final long executionId;
  private final int pipelineId;
  private final int workerIndex;
  private final OperatorProfile profile;
  private final int[] operatorIds;
  private final String[] operatorTypes;
  private final long[] outputRows;
  private final long[] timeNanos;
  private final long[] rowsDelta;
  private final long[] scan;
  private MorselEvent open;
  private ScanMetrics openScan;
  private int listSlice;
  private int listSlices = 1;
  private long listSliceRows = Long.MAX_VALUE;

  MorselTracker(
      boolean enabled,
      boolean timed,
      long executionId,
      int pipelineId,
      int workerIndex,
      List<PhysicalOperator> operators,
      OperatorProfile profile) {
    this.enabled = enabled;
    this.timed = timed;
    this.awaitingFirstClaim = timed;
    this.executionId = executionId;
    this.pipelineId = pipelineId;
    this.workerIndex = workerIndex;
    this.profile = profile;
    int count = enabled ? operators.size() : 0;
    this.operatorIds = new int[count];
    this.operatorTypes = new String[count];
    for (int i = 0; i < count; i++) {
      operatorIds[i] = operators.get(i).id();
      operatorTypes[i] = operators.get(i).type().name();
    }
    this.outputRows = new long[count];
    this.timeNanos = new long[count];
    this.rowsDelta = new long[count];
    this.scan = new long[enabled ? COPIED + COPY_REASONS.length : 0];
  }

  /**
   * A tracker whose gates are whether a recording enables the morsel events, and the task-worker
   * event, right now.
   */
  static MorselTracker forWorker(
      ExecutionContext execution, Pipeline pipeline, int workerIndex, OperatorProfile profile) {
    boolean enabled =
        (PlatformSupport.JFR && new MorselEvent().isEnabled())
            || (PlatformSupport.JFR && new OperatorMorselEvent().isEnabled());
    return new MorselTracker(
        enabled,
        (PlatformSupport.JFR && new TaskWorkerEvent().isEnabled()),
        execution.executionId(),
        pipeline.id(),
        workerIndex,
        pipeline.operators(),
        profile);
  }

  /**
   * Closes the previous morsel, if any, and opens the morsel {@code [start, end)} that source
   * {@code sourceOperatorId} just claimed. {@code scanMetrics} are the counters of the storage scan
   * that reads it, or null for a source without one; call this before the scan opens the range.
   */
  public void morselClaimed(int sourceOperatorId, long start, long end, ScanMetrics scanMetrics) {
    morselCount++;
    if (awaitingFirstClaim) {
      awaitingFirstClaim = false;
      firstClaimNanos = System.nanoTime();
    }
    if (!enabled) {
      return;
    }
    commitOpen();
    MorselEvent event = new MorselEvent();
    event.sourceOperatorId = sourceOperatorId;
    event.rangeStart = start;
    event.rangeEnd = end;
    open = event;
    openScan = scanMetrics;
    if (scanMetrics != null) {
      scan[PAGE_PINS] = scanMetrics.pagePins();
      scan[BYTES_READ] = scanMetrics.bytesRead();
      scan[BYTES_DECOMPRESSED] = scanMetrics.bytesDecompressed();
      for (CopyReason reason : COPY_REASONS) {
        scan[COPIED + reason.ordinal()] = scanMetrics.bytesCopied(reason);
      }
    }
    event.begin();
  }

  /**
   * Sets the list slice of the morsel just claimed: the pipeline's list-splitting extend expands
   * slice {@code slice} of every bound node's list cut into at most {@code slices} slices of {@code
   * sliceRows} rows (see {@code RelTableScan.sliceLists}); {@code (0, 1, any)} for whole lists.
   * Sources that split lists call it on every claim.
   */
  public void listSlice(int slice, int slices, long sliceRows) {
    listSlice = slice;
    listSlices = slices;
    listSliceRows = sliceRows;
  }

  /** The list slice of the current morsel. */
  public int listSlice() {
    return listSlice;
  }

  /** The most list slices of the current morsel, 1 for whole lists. */
  public int listSlices() {
    return listSlices;
  }

  /** The rows per list slice of the current morsel. */
  public long listSliceRows() {
    return listSliceRows;
  }

  /** The morsels this worker claimed; worker-local, with no synchronization. */
  long morselCount() {
    return morselCount;
  }

  /**
   * The {@link System#nanoTime()} of the worker's first claim, or {@code otherwise} if it claimed
   * none or the task-worker event was disabled when the worker started.
   */
  long firstClaimNanos(long otherwise) {
    return timed && !awaitingFirstClaim ? firstClaimNanos : otherwise;
  }

  /** Closes the last morsel of the source, if any. */
  public void sourceExhausted() {
    if (!enabled) {
      return;
    }
    commitOpen();
  }

  /**
   * Closes the open morsel of a worker whose run ended normally, if any: after {@link
   * #sourceExhausted} it does nothing.
   */
  void workerFinished() {
    if (!enabled || open == null) {
      return;
    }
    commitOpen();
  }

  private void commitOpen() {
    MorselEvent event = open;
    if (event == null) {
      // Before the first claim: the deltas start from here.
      snapshotOperators();
      return;
    }
    open = null;
    event.end();
    int last = operatorIds.length - 1;
    for (int i = 0; i <= last; i++) {
      rowsDelta[i] = profile.get(QueryProfile.Metric.OUTPUT_ROWS, operatorIds[i]) - outputRows[i];
    }
    if (event.shouldCommit()) {
      event.executionId = executionId;
      event.pipelineId = pipelineId;
      event.workerIndex = workerIndex;
      event.sourceOperatorType = operatorTypes[0];
      event.sourceRows = rowsDelta[0];
      event.sinkRows = last > 0 ? rowsDelta[last - 1] : 0;
      ScanMetrics metrics = openScan;
      if (metrics != null) {
        event.pagesPinned = metrics.pagePins() - scan[PAGE_PINS];
        event.bytesDecoded = metrics.bytesRead() - scan[BYTES_READ];
        event.bytesDecompressed = metrics.bytesDecompressed() - scan[BYTES_DECOMPRESSED];
        for (CopyReason reason : COPY_REASONS) {
          long bytes = metrics.bytesCopied(reason) - scan[COPIED + reason.ordinal()];
          switch (reason) {
            case DECODE -> event.copiedDecodeBytes = bytes;
            case COMPACT -> event.copiedCompactBytes = bytes;
            case INTEROP -> event.copiedInteropBytes = bytes;
            case SPILL -> event.copiedSpillBytes = bytes;
            case GROW -> event.copiedGrowBytes = bytes;
            case RESULT -> event.copiedResultBytes = bytes;
            // Only an Arrow export widens decimals or converts intervals and UUIDs; a scan records
            // none of them.
            case DECIMAL_WIDENING, INTERVAL_NANOS, UUID_BYTES -> {}
          }
        }
      }
      event.commit();
    }
    openScan = null;
    for (int i = 0; i <= last; i++) {
      OperatorMorselEvent operator = new OperatorMorselEvent();
      if (operator.shouldCommit()) {
        operator.executionId = executionId;
        operator.pipelineId = pipelineId;
        operator.workerIndex = workerIndex;
        operator.operatorId = operatorIds[i];
        operator.operatorType = operatorTypes[i];
        operator.rowsIn = i == 0 ? 0 : rowsDelta[i - 1];
        operator.rowsOut = rowsDelta[i];
        operator.timeNanos =
            profile.get(QueryProfile.Metric.TIME_NANOS, operatorIds[i]) - timeNanos[i];
        operator.commit();
      }
    }
    snapshotOperators();
  }

  private void snapshotOperators() {
    for (int i = 0; i < operatorIds.length; i++) {
      outputRows[i] = profile.get(QueryProfile.Metric.OUTPUT_ROWS, operatorIds[i]);
      timeNanos[i] = profile.get(QueryProfile.Metric.TIME_NANOS, operatorIds[i]);
    }
  }
}
