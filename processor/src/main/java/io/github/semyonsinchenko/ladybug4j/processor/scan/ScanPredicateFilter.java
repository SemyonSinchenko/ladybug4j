package io.github.semyonsinchenko.ladybug4j.processor.scan;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.PlatformSupport;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluationException;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluator;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluators;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.MeasuredStageBinding;
import io.github.semyonsinchenko.ladybug4j.processor.MeasuredStageTap;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorProfile;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.WorkerContext;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanRowFilter;
import io.github.semyonsinchenko.ladybug4j.storage.model.ServedParentRuns;
import io.github.semyonsinchenko.ladybug4j.storage.model.StringRangePredicate;
import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.Map;

/**
 * A node or relationship scan's scan predicates for one worker: one stage and one evaluator per
 * predicate over the worker's scan chunk, run in the order {@link #stageAt} gives; the scan decodes
 * a stage's slots only at the rows the earlier stages kept. A predicate that may raise runs after
 * every predicate that precedes it in application order ({@link ScanPredicates}), so it sees only
 * rows its guards kept and the order changes only the work, never the errors.
 *
 * <p>Predicates that keep most rows save no decoding while the scan decodes their slots twice and
 * the filters above evaluate them again, so the filter declines batches once its sampled rows kept
 * more than {@link #KEEP_LIMIT} of their input, and samples every {@link #SAMPLE_INTERVAL}th
 * declined batch to follow a change of selectivity. The counts are worker-local primitives. An
 * extend owns its predicates: no filter above re-applies them, so an owned filter never declines.
 *
 * <p>A stage the statement's code generation bound a {@link ScanPredicateStage} for ({@link
 * PredicateScan}) evaluates each call through a {@link MeasuredStageTap} over its binding: the
 * generated kernel or the interpreted evaluator, chosen per morsel (in adaptive mode by measured
 * time per input row, after the kernel's warm-up); every other stage through its interpreted
 * evaluator. Both give the same kept rows and the same error.
 *
 * <p>A stage that reads the bound group an extend flattens in place evaluates once per served
 * parent of the window, with that parent as the group's flat position; stages over the scan's own
 * slots and groups flat for the whole bound batch evaluate once per window.
 *
 * <p>With two or more stages the scan runs them in the statement's measured order ({@link
 * ScanPredicateOrder}), read once per batch in {@link #active()}. The filter counts, per stage, the
 * rows it was given and kept, and on every {@value #TIME_EVERY}th batch times each stage in two
 * parts: from {@link #stageAt} to the start of its evaluation, the decode of the slots no earlier
 * stage read (shared equally among them), and the evaluation itself, keeping per stage and per slot
 * the fastest timed call per row since the last flush. The counts are worker-local primitives added
 * to the order every {@value #FLUSH_BATCHES} batches and at close.
 *
 * <p>While the {@code ladybug4j.ScanPredicateWindows} JFR event is enabled at open, the filter
 * counts the windows each stage evaluates (worker-local primitives) and commits one event per stage
 * when it closes; otherwise the count is one null check per call.
 *
 * <p>Lifetime: worker-local; {@link #open} creates the evaluators and taps once the worker's scan
 * chunk carries its vectors, and {@link #close()} releases them.
 */
public final class ScanPredicateFilter implements ScanRowFilter, AutoCloseable {

  /** Every this many batches the stages are timed. */
  static final int TIME_EVERY = 16;

  /** The timed batch within each {@link #TIME_EVERY}: not the worker's first, which runs cold. */
  private static final int TIME_PHASE = 8;

  /** Every this many batches a worker adds its counts to the measured order. */
  static final int FLUSH_BATCHES = 64;

  private final ScanPredicates source;
  private final boolean[] reads;
  private final boolean[][] stageReads;
  private final List<ExpressionDescription> expressions;
  private final ExpressionEvaluator[] evaluators;
  private final MeasuredStageTap<ScanPredicateStage>[] taps;
  private final SelectionCursor cursor = new SelectionCursor();
  private final boolean owned;
  private final boolean[] readsParents;
  // Slots only the owned predicates read: not written at the rows that pass.
  private final boolean[] unemitted;
  private final int[] dictionarySlots;
  private final ByteRangePredicate[] rangePredicates;
  // Per stage, the slot a null-test stage tests, or -1, and whether it keeps the null rows.
  private final int[] nullTestSlots;
  private final boolean[] keepsNulls;
  private final int parentChunkPosition;
  // The chunk the extend flattens in place, while open, when a stage reads it.
  private DataChunk parentChunk;

  /** The kept share of sampled rows above which the scan stops applying the predicates. */
  static final double KEEP_LIMIT = 0.5;

  /** While declining, every this many batches is filtered again to refresh the counts. */
  public static final int SAMPLE_INTERVAL = 16;

  /** Rows above which the counts halve, so older batches weigh less. */
  private static final long DECAY_ROWS = 1L << 20;

  /** Window-size buckets: empty windows, then {@code [2^k, 2^(k+1))} up to 2^31. */
  private static final int WINDOW_BUCKETS = 33;

  private long rowsIn;
  private long rowsKept;
  private long batches;

  // The statement's measured order, null with one stage; the order this batch runs in and each
  // stage's position in it; per stage the rows given, kept and timed and the timed evaluation
  // nanoseconds, per slot the timed decode nanoseconds and rows, since the last flush; the stage
  // timed now (-1 for none), when its timing started and when its evaluation started.
  private ScanPredicateOrder sharedOrder;
  private int[] order;
  private final int[] positionOf;
  private long[] stageRows;
  private long[] stageKept;
  private long[] stageNanos;
  private long[] stageTimedRows;
  private long[] slotNanos;
  private long[] slotTimedRows;
  private boolean timing;
  private int timedStage = -1;
  private long stageStart;
  private long evaluationStart;
  private int unflushedBatches;
  private long orderChanges;
  private OperatorProfile profile;
  private int profiledOperator;

  // Window diagnostics, null unless the JFR event was enabled at open: per stage the calls, rows
  // in, rows kept, smallest and largest window, and calls per window-size bucket.
  private long[][] windows;
  private int[][] windowBounds;
  private long executionId;
  private int pipelineId;
  private int operatorId;

  ScanPredicateFilter(
      ScanPredicates source,
      boolean[] reads,
      boolean[][] stageReads,
      List<ExpressionDescription> expressions,
      boolean owned,
      boolean[] readsParents,
      int parentChunkPosition,
      boolean[] unemitted) {
    this.source = source;
    this.owned = owned;
    this.unemitted = unemitted;
    this.order = new int[expressions.size()];
    this.positionOf = new int[expressions.size()];
    for (int stage = 0; stage < order.length; stage++) {
      order[stage] = stage;
      positionOf[stage] = stage;
    }
    this.readsParents = readsParents;
    this.parentChunkPosition = parentChunkPosition;
    this.reads = reads;
    this.stageReads = stageReads;
    this.expressions = List.copyOf(expressions);
    this.evaluators = new ExpressionEvaluator[expressions.size()];
    this.taps = newTaps(expressions.size());
    this.dictionarySlots = new int[expressions.size()];
    this.rangePredicates = new ByteRangePredicate[expressions.size()];
    this.nullTestSlots = new int[expressions.size()];
    this.keepsNulls = new boolean[expressions.size()];
    for (int stage = 0; stage < nullTestSlots.length; stage++) {
      boolean nullTest = !readsParents[stage] && isNullTest(expressions.get(stage));
      nullTestSlots[stage] = nullTest ? onlySlot(stageReads[stage]) : -1;
      keepsNulls[stage] = nullTest && keepsNulls(expressions.get(stage));
    }
    for (int stage = 0; stage < dictionarySlots.length; stage++) {
      dictionarySlots[stage] =
          readsParents[stage] ? -1 : dictionarySlot(expressions.get(stage), stageReads[stage]);
      if (dictionarySlots[stage] >= 0) {
        rangePredicates[stage] = ByteRangePredicate.of(expressions.get(stage));
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static MeasuredStageTap<ScanPredicateStage>[] newTaps(int stages) {
    return (MeasuredStageTap<ScanPredicateStage>[]) new MeasuredStageTap<?>[stages];
  }

  /**
   * Whether {@code expression} is {@code IS NULL} or {@code IS NOT NULL} of a column reference
   * itself, which tests the column's validity and nothing else.
   */
  static boolean isNullTest(ExpressionDescription expression) {
    return expression instanceof ExpressionDescription.Function function
        && function.children().size() == 1
        && function.children().getFirst() instanceof ExpressionDescription.Reference
        && (function.kernel().implementation() == ScalarImplementation.IS_NULL
            || function.kernel().implementation() == ScalarImplementation.IS_NOT_NULL);
  }

  private static boolean keepsNulls(ExpressionDescription nullTest) {
    return ((ExpressionDescription.Function) nullTest).kernel().implementation()
        == ScalarImplementation.IS_NULL;
  }

  /** The one slot {@code reads} marks, or -1 when it marks none or several. */
  private static int onlySlot(boolean[] reads) {
    int slot = -1;
    for (int candidate = 0; candidate < reads.length; candidate++) {
      if (reads[candidate]) {
        if (slot >= 0) {
          return -1;
        }
        slot = candidate;
      }
    }
    return slot;
  }

  /**
   * The one slot {@code expression} reads when it reads exactly one and every reference in it is a
   * {@code STRING}; otherwise -1. Every scalar function is deterministic, so the predicate is then
   * a function of that one value, and so is any value error it raises ({@link #rowFailure}).
   */
  private static int dictionarySlot(ExpressionDescription expression, boolean[] reads) {
    int slot = -1;
    for (int candidate = 0; candidate < reads.length; candidate++) {
      if (reads[candidate]) {
        if (slot >= 0) {
          return -1;
        }
        slot = candidate;
      }
    }
    if (slot < 0 || !readsOnlyStrings(expression)) {
      return -1;
    }
    return slot;
  }

  private static boolean readsOnlyStrings(ExpressionDescription expression) {
    return switch (expression) {
      case ExpressionDescription.Reference reference -> reference.type() == LogicalTypeId.STRING;
      case ExpressionDescription.Literal _,
          ExpressionDescription.Parameter _,
          ExpressionDescription.LambdaVariable _ ->
          true;
      case ExpressionDescription.Function function -> allReadOnlyStrings(function.children());
      case ExpressionDescription.Case caseExpression ->
          allReadOnlyStrings(caseExpression.children());
      case ExpressionDescription.ListLambda lambda ->
          readsOnlyStrings(lambda.list()) && readsOnlyStrings(lambda.body());
    };
  }

  private static boolean allReadOnlyStrings(List<ExpressionDescription> expressions) {
    for (ExpressionDescription expression : expressions) {
      if (!readsOnlyStrings(expression)) {
        return false;
      }
    }
    return true;
  }

  /**
   * Creates the evaluators over the worker's chunks, and a tap over every stage {@code generated}
   * binds; a stage with a tap evaluates on the path its tap chooses. {@code operatorId} names the
   * scan in diagnostics and the profile. On failure the created ones are closed.
   */
  void open(
      WorkerContext worker,
      int operatorId,
      Map<Integer, MeasuredStageBinding<ScanPredicateStage>> generated) {
    try {
      if ((PlatformSupport.JFR && new ScanPredicateWindowsEvent().isEnabled())) {
        windows = new long[evaluators.length][3 + WINDOW_BUCKETS];
        windowBounds = new int[evaluators.length][2];
        for (int[] bounds : windowBounds) {
          bounds[0] = Integer.MAX_VALUE;
        }
        this.executionId = worker.execution().executionId();
        this.pipelineId = worker.pipeline().id();
        this.operatorId = operatorId;
      }
      for (boolean reads : readsParents) {
        if (reads) {
          parentChunk = worker.chunk(parentChunkPosition);
        }
      }
      for (int i = 0; i < taps.length; i++) {
        MeasuredStageBinding<ScanPredicateStage> binding = generated.get(i);
        if (binding != null) {
          taps[i] = new MeasuredStageTap<>(worker, operatorId, binding);
        }
      }
      if (evaluators.length > 1) {
        sharedOrder = worker.execution().scanPredicateOrders().of(source);
        stageRows = new long[evaluators.length];
        stageKept = new long[evaluators.length];
        stageNanos = new long[evaluators.length];
        stageTimedRows = new long[evaluators.length];
        slotNanos = new long[sharedOrder.slots()];
        slotTimedRows = new long[sharedOrder.slots()];
        follow(sharedOrder.order());
        profile = worker.profile();
        profiledOperator = operatorId;
      }
      for (int i = 0; i < evaluators.length; i++) {
        evaluators[i] =
            ExpressionEvaluators.create(
                expressions.get(i),
                worker.chunks(),
                worker.parameters(),
                worker.governor(),
                worker.scope());
      }
    } catch (RuntimeException | Error failure) {
      close();
      throw failure;
    }
  }

  @Override
  public boolean active() {
    batches++;
    if (sharedOrder != null) {
      nextBatch();
    }
    return owned || applies(rowsIn, rowsKept, batches);
  }

  /** Starts a batch under the measured order: timing, a periodic flush, the current order. */
  private void nextBatch() {
    timing = batches % TIME_EVERY == TIME_PHASE;
    timedStage = -1;
    if (++unflushedBatches >= FLUSH_BATCHES) {
      flushOrder();
    }
    int[] current = sharedOrder.order();
    if (current != order) {
      follow(current);
      orderChanges++;
    }
  }

  private void follow(int[] current) {
    order = current;
    for (int position = 0; position < current.length; position++) {
      positionOf[current[position]] = position;
    }
  }

  /** Adds this worker's counts since the last flush to the measured order and clears them. */
  private void flushOrder() {
    unflushedBatches = 0;
    sharedOrder.add(stageRows, stageKept, stageNanos, stageTimedRows, slotNanos, slotTimedRows);
    java.util.Arrays.fill(stageRows, 0);
    java.util.Arrays.fill(stageKept, 0);
    java.util.Arrays.fill(stageNanos, 0);
    java.util.Arrays.fill(stageTimedRows, 0);
    java.util.Arrays.fill(slotNanos, 0);
    java.util.Arrays.fill(slotTimedRows, 0);
  }

  @Override
  public int stageAt(int position) {
    int stage = order[position];
    if (timing) {
      timedStage = stage;
      stageStart = System.nanoTime();
      evaluationStart = stageStart;
    }
    return stage;
  }

  /** Whether batch {@code batch} (counted from one) is filtered after these sampled counts. */
  public static boolean applies(long rowsIn, long rowsKept, long batch) {
    return rowsKept <= KEEP_LIMIT * rowsIn || batch % SAMPLE_INTERVAL == 0;
  }

  @Override
  public int stages() {
    return evaluators.length;
  }

  @Override
  public boolean reads(int stage, int slot) {
    return slot < stageReads[stage].length && stageReads[stage][slot];
  }

  @Override
  public boolean reads(int slot) {
    return slot < reads.length && reads[slot];
  }

  @Override
  public int nullTestSlot(int stage) {
    return nullTestSlots[stage];
  }

  @Override
  public boolean keepsNulls(int stage) {
    return keepsNulls[stage];
  }

  @Override
  public boolean emits(int slot) {
    return !owned || slot >= unemitted.length || !unemitted[slot];
  }

  @Override
  public boolean readsParents(int stage) {
    return readsParents[stage];
  }

  @Override
  public int filter(int stage, DataChunk output, int count, int[] kept) {
    startEvaluation(stage);
    countRowsIn(stage, count);
    int passing = evaluate(stage, output, count, kept);
    countRowsKept(stage, count, passing);
    return passing;
  }

  @Override
  public int dictionarySlot(int stage) {
    return dictionarySlots[stage];
  }

  @Override
  public StringRangePredicate rangePredicate(int stage) {
    return rangePredicates[stage];
  }

  @Override
  public int filterValues(int stage, DataChunk output, int count, int[] kept) {
    if (dictionarySlots[stage] < 0) {
      throw new IllegalStateException("stage " + stage + " has no dictionary slot");
    }
    startEvaluation(stage);
    return evaluate(stage, output, count, kept);
  }

  @Override
  public RuntimeException rowFailure(RuntimeException valueFailure, int row) {
    if (valueFailure instanceof ExpressionEvaluationException failure) {
      return new ExpressionEvaluationException(failure.source(), row, failure.failure());
    }
    return null;
  }

  @Override
  public void countRows(int stage, int count, int passing) {
    countRowsIn(stage, count);
    countRowsKept(stage, count, passing);
  }

  private int evaluate(int stage, DataChunk output, int count, int[] kept) {
    MeasuredStageTap<ScanPredicateStage> tap = taps[stage];
    if (tap == null) {
      return interpreted(stage, output, kept);
    }
    ScanPredicateStage kernel = tap.stage();
    long start = tap.start();
    int passing =
        kernel != null
            ? kernel.filter(output, 0, count, kept, 0)
            : interpreted(stage, output, kept);
    tap.end(start, count);
    if (kernel != null) {
      tap.generated(count);
    }
    return passing;
  }

  private int interpreted(int stage, DataChunk output, int[] kept) {
    return evaluators[stage].select(output) ? keptRows(output.state().selection(), kept, 0) : 0;
  }

  /**
   * A stage that reads the extend's bound side, one served parent at a time: each run exposes its
   * parent as the flat position of the chunk the extend flattens, the state the extend serves the
   * parent in afterwards, and the stage evaluates the run's rows {@code ALL(start, length)}. Runs
   * ascend, so kept rows ascend and the first failing row is the unfused plan's.
   */
  @Override
  public int filter(int stage, DataChunk output, int count, int[] kept, ServedParentRuns parents) {
    startEvaluation(stage);
    countRowsIn(stage, count);
    int passing = 0;
    MeasuredStageTap<ScanPredicateStage> tap = taps[stage];
    ScanPredicateStage kernel = tap == null ? null : tap.stage();
    long started = tap == null ? 0 : tap.start();
    ExpressionEvaluator evaluator = evaluators[stage];
    for (int run = 0; run < parents.count(); run++) {
      int start = parents.start(run);
      int length = parents.end(run) - start;
      parentChunk.setFlatSingleValue(parents.position(run));
      parentChunk.setCount(1);
      if (kernel != null) {
        passing += kernel.filter(output, start, length, kept, passing);
      } else {
        output.selectRange(start, length);
        if (evaluator.select(output)) {
          passing += keptRows(output.state().selection(), kept, passing);
        }
      }
    }
    if (tap != null) {
      tap.end(started, count);
      if (kernel != null) {
        tap.generated(count);
      }
    }
    countRowsKept(stage, count, passing);
    return passing;
  }

  private void countRowsIn(int stage, int count) {
    if (positionOf[stage] == 0) {
      if (rowsIn > DECAY_ROWS) {
        rowsIn >>= 1;
        rowsKept >>= 1;
      }
      rowsIn += count;
    }
  }

  private void countRowsKept(int stage, int count, int passing) {
    if (passing == 0 || positionOf[stage] == evaluators.length - 1) {
      rowsKept += passing;
    }
    if (sharedOrder != null) {
      countStage(stage, count, passing);
    }
    if (windows != null) {
      recordWindow(stage, count, passing);
    }
  }

  /** Ends the decode part of the timed stage: the scan decoded its slots and now evaluates it. */
  private void startEvaluation(int stage) {
    if (stage == timedStage) {
      evaluationStart = System.nanoTime();
    }
  }

  /** The measured order's counts of one stage, ending its timing when it is the timed one. */
  private void countStage(int stage, int count, int passing) {
    stageRows[stage] += count;
    stageKept[stage] += passing;
    if (stage == timedStage) {
      long nanos = System.nanoTime() - evaluationStart;
      if (faster(nanos, count, stageNanos[stage], stageTimedRows[stage])) {
        stageNanos[stage] = nanos;
        stageTimedRows[stage] = count;
      }
      addDecode(stage, evaluationStart - stageStart, count);
      timedStage = -1;
    }
  }

  /**
   * Whether {@code nanos} over {@code rows} is the first sample or faster per row than the kept.
   */
  private static boolean faster(long nanos, int rows, long keptNanos, long keptRows) {
    return rows > 0 && (keptRows == 0 || (double) nanos * keptRows < (double) keptNanos * rows);
  }

  /**
   * Shares {@code nanos} of decoding equally among the slots {@code stage} reads that no stage
   * before it in this batch's order read, the slots the scan decoded for it, keeping each slot's
   * fastest share per row.
   */
  private void addDecode(int stage, long nanos, int count) {
    int fresh = 0;
    for (int slot = 0; slot < slotNanos.length; slot++) {
      if (decodedFor(stage, slot)) {
        fresh++;
      }
    }
    if (fresh == 0) {
      return;
    }
    long share = nanos / fresh;
    for (int slot = 0; slot < slotNanos.length; slot++) {
      if (decodedFor(stage, slot) && faster(share, count, slotNanos[slot], slotTimedRows[slot])) {
        slotNanos[slot] = share;
        slotTimedRows[slot] = count;
      }
    }
  }

  private boolean decodedFor(int stage, int slot) {
    if (!sharedOrder.reads(stage, slot)) {
      return false;
    }
    for (int position = 0; position < positionOf[stage]; position++) {
      if (sharedOrder.reads(order[position], slot)) {
        return false;
      }
    }
    return true;
  }

  /**
   * Copies the positions of the selection a stage's evaluator published into {@code kept} from
   * {@code offset} on: an {@code INDEXED} selection (what a filter kernel writes over the scan's
   * {@code ALL} window) in one bulk copy of its little-endian positions, any other form through the
   * cursor.
   */
  private int keptRows(SelectionVector selection, int[] kept, int offset) {
    if (selection.form() == SelectionForm.INDEXED) {
      int count = (int) selection.selectedCount();
      MemorySegment.copy(
          selection.positionsSegment(), NativeLayouts.LE_INT, 0, kept, offset, count);
      return count;
    }
    int passing = 0;
    cursor.reset(selection);
    for (int position = cursor.next(); position >= 0; position = cursor.next()) {
      kept[offset + passing++] = position;
    }
    return passing;
  }

  private void recordWindow(int stage, int count, int passing) {
    long[] counts = windows[stage];
    counts[0]++;
    counts[1] += count;
    counts[2] += passing;
    counts[3 + (32 - Integer.numberOfLeadingZeros(count))]++;
    int[] bounds = windowBounds[stage];
    bounds[0] = Math.min(bounds[0], count);
    bounds[1] = Math.max(bounds[1], count);
  }

  /** Commits the window diagnostics of every stage that evaluated a window. */
  private void commitWindows() {
    for (int stage = 0; stage < windows.length; stage++) {
      long[] counts = windows[stage];
      if (counts[0] == 0) {
        continue;
      }
      ScanPredicateWindowsEvent event = new ScanPredicateWindowsEvent();
      event.executionId = executionId;
      event.pipelineId = pipelineId;
      event.operatorId = operatorId;
      event.stage = stage;
      event.owned = owned;
      event.generated = taps[stage] != null;
      event.calls = counts[0];
      event.rowsIn = counts[1];
      event.rowsKept = counts[2];
      event.minWindow = windowBounds[stage][0];
      event.maxWindow = windowBounds[stage][1];
      StringBuilder histogram = new StringBuilder();
      for (int bucket = 0; bucket < WINDOW_BUCKETS; bucket++) {
        long calls = counts[3 + bucket];
        if (calls > 0) {
          histogram
              .append(histogram.isEmpty() ? "" : " ")
              .append(bucket == 0 ? 0L : 1L << (bucket - 1))
              .append(':')
              .append(calls);
        }
      }
      event.histogram = histogram.toString();
      event.commit();
    }
    windows = null;
  }

  @Override
  public void close() {
    RuntimeException failure = null;
    parentChunk = null;
    if (sharedOrder != null && stageRows != null) {
      flushOrder();
      sharedOrder = null;
      profile.add(QueryProfile.Metric.PREDICATE_ORDER_CHANGES, profiledOperator, orderChanges);
    }
    if (windows != null) {
      commitWindows();
    }
    for (int i = 0; i < taps.length; i++) {
      MeasuredStageTap<ScanPredicateStage> tap = taps[i];
      taps[i] = null;
      if (tap == null) {
        continue;
      }
      try {
        tap.close();
      } catch (RuntimeException closeFailure) {
        failure = Cleanup.attach(failure, closeFailure);
      }
    }
    for (int i = 0; i < evaluators.length; i++) {
      ExpressionEvaluator evaluator = evaluators[i];
      evaluators[i] = null;
      if (evaluator == null) {
        continue;
      }
      try {
        evaluator.close();
      } catch (RuntimeException closeFailure) {
        failure = Cleanup.attach(failure, closeFailure);
      }
    }
    if (failure != null) {
      throw failure;
    }
  }
}
