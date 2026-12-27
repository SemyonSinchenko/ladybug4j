package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.function.CastRules;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ValueWriter;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import java.util.List;
import java.util.concurrent.CancellationException;

/**
 * {@code LIST_REDUCE} ({@code src/function/list/list_reduce.cpp}): the lambda {@code (x, y) ->
 * body} folded over each list from its first element, {@code x} the value so far and {@code y} the
 * next element; a one-element list reduces to its element, a null list to null, and an empty list
 * fails with native's runtime error.
 *
 * <p>The parents of a batch are reduced in chunks of consecutive selected positions, at most {@link
 * ListLambdaEvaluator#CHILD_BATCH} lists each. A chunk keeps each list's value so far in a carry
 * vector, one row per list. Step {@code k} gathers the lists longer than {@code k} into the child
 * domain, {@code x} from the carry and {@code y} the list's element {@code k}, with each list's
 * captured parent values, evaluates the body once, and writes the next carry: the body's value for
 * those lists and the unchanged value for the lists already done. Carrying a finished list costs a
 * copy per step, so a chunk closes before a list whose length would make its carried copies exceed
 * the useful steps by more than {@link #CHUNK_SLACK}. When a chunk's longest list is reduced, every
 * list's value is written to its parent position, in ascending order. Cancellation is checked
 * before every step.
 *
 * <p>Errors: an empty list fails before any step of the batch, at its parent position; the body's
 * first error in a step is reported at the failing list's parent position, and the batch's result
 * is unpublished.
 *
 * <p>Lifetime: worker-local; owns the child domain chunk, its capture vectors, the two carry
 * vectors and their chunk, the writers, and its child evaluators, all allocated once at creation
 * and closed exactly once.
 */
public final class ListReduceEvaluator implements ExpressionEvaluator {

  /** The carried copies a chunk may spend beyond its useful steps, in values. */
  static final int CHUNK_SLACK = ListLambdaEvaluator.CHILD_BATCH;

  private final ExpressionDescription.ListLambda description;
  private final ExpressionEvaluator list;
  private final ExpressionEvaluator body;
  private final DataChunk domain;
  private final ValueVector accumulator;
  private final ValueVector element;
  private final ValueVector[] captures;
  private final ValueVector[] captureSources;
  private final boolean[] captureFlat;
  private final ValueWriter accumulatorWriter;
  private final ValueWriter elementWriter;
  private final ValueWriter[] captureWriters;
  private final DataChunk carryChunk;
  private final ValueVector[] carries;
  private final ValueWriter carryWriter;
  private final ValueWriter resultWriter;
  private final DataChunk flatChunk;
  private final ValueVector result;
  private final boolean flat;
  private final boolean listFlat;
  private final boolean text;
  private final MemoryMetrics metrics;
  private final SelectionCursor cursor = new SelectionCursor();
  // A chunk's lists: parent position, first element row and size; and a step's active lanes.
  private final int[] parents = new int[ListLambdaEvaluator.CHILD_BATCH];
  private final int[] starts = new int[ListLambdaEvaluator.CHILD_BATCH];
  private final int[] sizes = new int[ListLambdaEvaluator.CHILD_BATCH];
  private final int[] active = new int[ListLambdaEvaluator.CHILD_BATCH];
  private int lanes;
  private int longest;
  private long useful;
  private int carry;
  private long copiedBytes;
  private VectorView elements;
  private boolean closed;

  private ListReduceEvaluator(Parts parts) {
    this.description = parts.description;
    this.list = parts.list;
    this.body = parts.body;
    this.domain = parts.domain;
    this.accumulator = parts.accumulator;
    this.element = parts.element;
    this.captures = parts.captures;
    this.captureSources = parts.captureSources;
    this.captureFlat = parts.captureFlat;
    this.accumulatorWriter = parts.accumulatorWriter;
    this.elementWriter = parts.elementWriter;
    this.captureWriters = parts.captureWriters;
    this.carryChunk = parts.carryChunk;
    this.carries = parts.carries;
    this.carryWriter = parts.carryWriter;
    this.resultWriter = parts.resultWriter;
    this.flatChunk = parts.flatChunk;
    this.result = parts.result;
    this.flat = parts.flatChunk != null;
    this.listFlat = list.isResultFlat();
    this.text = parts.result.layout().form() == VectorLayout.Form.UTF8;
    this.metrics = parts.metrics;
  }

  /** The parts created by {@link ExpressionEvaluators}, in creation order for cleanup. */
  static final class Parts {
    ExpressionDescription.ListLambda description;
    ExpressionEvaluator list;
    ExpressionEvaluator body;
    DataChunk domain;
    ValueVector accumulator;
    ValueVector element;
    ValueVector[] captures;
    ValueVector[] captureSources;
    boolean[] captureFlat;
    ValueWriter accumulatorWriter;
    ValueWriter elementWriter;
    ValueWriter[] captureWriters;
    DataChunk carryChunk;
    ValueVector[] carries;
    ValueWriter carryWriter;
    ValueWriter resultWriter;
    DataChunk flatChunk;
    ValueVector result;
    MemoryMetrics metrics;

    /** Closes whatever was created, children last-first; idempotent per part. */
    void close() {
      if (result != null && flatChunk == null) {
        result.close();
      }
      if (flatChunk != null) {
        flatChunk.close();
      }
      closeWriter(resultWriter);
      closeWriter(carryWriter);
      if (carryChunk != null) {
        carryChunk.close();
      }
      if (captureWriters != null) {
        for (ValueWriter writer : captureWriters) {
          closeWriter(writer);
        }
      }
      closeWriter(elementWriter);
      closeWriter(accumulatorWriter);
      if (body != null) {
        body.close();
      }
      if (domain != null) {
        domain.close();
      }
      if (list != null) {
        list.close();
      }
    }

    private static void closeWriter(ValueWriter writer) {
      if (writer != null) {
        writer.close();
      }
    }
  }

  /**
   * Allocates the child domain: the element variable's vector in slot 0, one vector per captured
   * source in slots 1 onward, then the accumulator variable's vector; and the two carry vectors in
   * a chunk of their own. The caller builds the body over the domain afterwards.
   */
  static void allocateDomain(
      Parts parts, List<LogicalType> captureTypes, MemoryGovernor governor, MemoryScope scope) {
    int capacity = ListLambdaEvaluator.CHILD_BATCH;
    LogicalType elementType = CastRules.elementType(parts.description.list().logicalType());
    VectorLayout layout = NestedVectors.layoutOf(elementType);
    parts.metrics = governor.metrics();
    parts.domain = DataChunk.create(capacity, governor, scope);
    parts.domain.setUnflat();
    parts.element = ValueVector.allocate(layout, capacity, parts.domain.state(), governor, scope);
    parts.domain.setVector(0, parts.element);
    parts.elementWriter = new ValueWriter(layout, capacity, governor);
    parts.captures = new ValueVector[captureTypes.size()];
    parts.captureWriters = new ValueWriter[captureTypes.size()];
    for (int i = 0; i < captureTypes.size(); i++) {
      VectorLayout captureLayout = NestedVectors.layoutOf(captureTypes.get(i));
      parts.captures[i] =
          ValueVector.allocate(captureLayout, capacity, parts.domain.state(), governor, scope);
      parts.domain.setVector(i + 1, parts.captures[i]);
      parts.captureWriters[i] = new ValueWriter(captureLayout, capacity, governor);
    }
    parts.accumulator =
        ValueVector.allocate(layout, capacity, parts.domain.state(), governor, scope);
    parts.domain.setVector(captureTypes.size() + 1, parts.accumulator);
    parts.accumulatorWriter = new ValueWriter(layout, capacity, governor);
    parts.carryChunk = DataChunk.create(capacity, governor, scope);
    parts.carryChunk.setUnflat();
    parts.carries = new ValueVector[2];
    for (int i = 0; i < 2; i++) {
      parts.carries[i] =
          ValueVector.allocate(layout, capacity, parts.carryChunk.state(), governor, scope);
      parts.carryChunk.setVector(i, parts.carries[i]);
    }
    // A next carry copies from the body's result and from the previous carry.
    parts.carryWriter = new ValueWriter(layout, capacity, 2, governor);
  }

  /**
   * Allocates the result in the list's or the first unflat capture's domain, or in an owned one-row
   * flat chunk, and completes the evaluator.
   *
   * @throws IllegalStateException if the list and a capture read unflat vectors of two
   *     factorization domains, a planner invariant violation
   */
  static ListReduceEvaluator complete(Parts parts, MemoryGovernor governor, MemoryScope scope) {
    DataChunkState shared = parts.list.isResultFlat() ? null : parts.list.resultVector().state();
    for (int i = 0; i < parts.captureSources.length; i++) {
      if (parts.captureFlat[i]) {
        continue;
      }
      DataChunkState state = parts.captureSources[i].state();
      if (shared == null) {
        shared = state;
      } else if (shared != state) {
        throw new IllegalStateException(
            "planner invariant violated: "
                + parts.description.source().renderedText()
                + " captures unflat vectors of two factorization domains");
      }
    }
    VectorLayout layout = NestedVectors.layoutOf(parts.description.logicalType());
    if (shared != null) {
      parts.result = ValueVector.allocate(layout, shared.capacity(), shared, governor, scope);
    } else {
      parts.flatChunk = DataChunk.create(1, governor, scope);
      parts.flatChunk.setFlatSingleValue(0);
      parts.flatChunk.setCount(1);
      parts.result = ValueVector.allocate(layout, 1, parts.flatChunk.state(), governor, scope);
      parts.flatChunk.setVector(0, parts.result);
    }
    parts.resultWriter = new ValueWriter(layout, parts.result.capacity(), governor);
    return new ListReduceEvaluator(parts);
  }

  @Override
  public ValueVector resultVector() {
    return result;
  }

  @Override
  public DataChunk ownedResultChunk() {
    return flatChunk;
  }

  @Override
  public boolean isResultFlat() {
    return flat;
  }

  @Override
  public void evaluate() {
    result.setBaseAndCount(0, 0);
    list.evaluate();
    SelectionVector selection = result.state().selection();
    int lastPosition = selection.lastPosition();
    ValueVector lists = list.resultVector();
    VectorView view = lists.view();
    int listRow = listFlat ? lists.state().selection().lastPosition() : 0;
    elements = view.child(0);
    result.resetForReuse();
    result.setBaseAndCount(0, lastPosition + 1);
    try {
      requireNonEmpty(selection, view, listRow);
      resultWriter.bind(result);
      copiedBytes = 0;
      lanes = 0;
      longest = 0;
      useful = 0;
      cursor.reset(selection);
      for (int position = cursor.next(); position >= 0; position = cursor.next()) {
        int row = listFlat ? listRow : position;
        if (!view.isValid(row)) {
          reduceChunk();
          resultWriter.setNull(position);
          continue;
        }
        int start = view.listStart(row);
        int size = view.listEnd(row) - start;
        if (!fits(size)) {
          reduceChunk();
        }
        parents[lanes] = position;
        starts[lanes] = start;
        sizes[lanes] = size;
        lanes++;
        longest = Math.max(longest, size);
        useful += size;
      }
      reduceChunk();
      resultWriter.finish();
      copiedBytes += resultWriter.takeCopiedBytes();
      if (copiedBytes > 0) {
        metrics.recordCopy(CopyReason.RESULT, copiedBytes);
      }
    } catch (RuntimeException | Error failure) {
      result.setBaseAndCount(0, 0);
      throw failure;
    } finally {
      elements = null;
    }
  }

  /** Native's error for the first empty list in parent order, before any step runs. */
  private void requireNonEmpty(SelectionVector selection, VectorView view, int listRow) {
    cursor.reset(selection);
    for (int position = cursor.next(); position >= 0; position = cursor.next()) {
      int row = listFlat ? listRow : position;
      if (view.isValid(row) && view.listEnd(row) == view.listStart(row)) {
        throw new ExpressionEvaluationException(
            description.source(),
            position,
            FunctionValueException.runtime("Cannot execute list_reduce on an empty list."));
      }
    }
  }

  /**
   * Whether a list of {@code size} elements joins the open chunk: the chunk has a free lane and its
   * carried copies stay within the useful steps plus {@link #CHUNK_SLACK}.
   */
  private boolean fits(int size) {
    if (lanes == 0) {
      return true;
    }
    if (lanes == ListLambdaEvaluator.CHILD_BATCH) {
      return false;
    }
    long steps = Math.max(longest, size);
    long total = (lanes + 1L) * steps;
    long work = useful + size;
    return total - work <= work + CHUNK_SLACK;
  }

  /** Reduces the open chunk's lists and writes their values to their parent positions. */
  private void reduceChunk() {
    if (lanes == 0) {
      return;
    }
    carry = 0;
    ValueVector first = carries[carry];
    first.resetForReuse();
    first.setBaseAndCount(0, lanes);
    carryWriter.bind(first);
    for (int lane = 0; lane < lanes; lane++) {
      carryWriter.copy(1, elements, starts[lane], lane);
    }
    carryWriter.finish();
    copiedBytes += carryWriter.takeCopiedBytes();
    for (int step = 1; step < longest; step++) {
      step(step);
    }
    VectorView values = carries[carry].view();
    for (int lane = 0; lane < lanes; lane++) {
      writeResult(values, lane, parents[lane]);
    }
    lanes = 0;
    longest = 0;
    useful = 0;
  }

  /** One fold step over the chunk's lists longer than {@code step}. */
  private void step(int step) {
    if (Thread.currentThread().isInterrupted()) {
      throw new CancellationException(
          "list_reduce " + description.source().renderedText() + " cancelled between steps");
    }
    int count = 0;
    for (int lane = 0; lane < lanes; lane++) {
      if (sizes[lane] > step) {
        active[count++] = lane;
      }
    }
    VectorView previous = carries[carry].view();
    fillDomain(previous, count, step);
    try {
      body.evaluate();
    } catch (ExpressionEvaluationException failure) {
      int failed = Math.min(Math.max(failure.row(), 0), count - 1);
      throw new ExpressionEvaluationException(
          failure.source(), parents[active[failed]], failure.failure());
    }
    VectorView values = body.resultVector().view();
    int fixedRow =
        body.isResultFlat() ? body.resultVector().state().selection().lastPosition() : -1;
    ValueVector next = carries[1 - carry];
    next.resetForReuse();
    next.setBaseAndCount(0, lanes);
    carryWriter.bind(next);
    int at = 0;
    for (int lane = 0; lane < lanes; lane++) {
      if (at < count && active[at] == lane) {
        carryWriter.copy(0, values, fixedRow >= 0 ? fixedRow : at, lane);
        at++;
      } else {
        carryWriter.copy(1, previous, lane, lane);
      }
    }
    carryWriter.finish();
    copiedBytes += carryWriter.takeCopiedBytes();
    carry = 1 - carry;
  }

  /**
   * Copies the active lists' values so far, their element {@code step}, and their parents' captured
   * values into the child domain.
   */
  private void fillDomain(VectorView previous, int count, int step) {
    domain.reset(count);
    domain.selectAll(count);
    accumulator.setBaseAndCount(0, count);
    accumulatorWriter.bind(accumulator);
    element.setBaseAndCount(0, count);
    elementWriter.bind(element);
    for (int i = 0; i < count; i++) {
      int lane = active[i];
      accumulatorWriter.copy(previous, lane, i);
      elementWriter.copy(elements, starts[lane] + step, i);
    }
    accumulatorWriter.finish();
    elementWriter.finish();
    copiedBytes += accumulatorWriter.takeCopiedBytes() + elementWriter.takeCopiedBytes();
    for (int c = 0; c < captures.length; c++) {
      ValueVector source = captureSources[c];
      VectorView sourceView = source.view();
      int fixed = captureFlat[c] ? source.state().selection().lastPosition() : -1;
      ValueVector target = captures[c];
      target.setBaseAndCount(0, count);
      ValueWriter writer = captureWriters[c];
      writer.bind(target);
      for (int i = 0; i < count; i++) {
        writer.copy(sourceView, fixed >= 0 ? fixed : parents[active[i]], i);
      }
      writer.finish();
      copiedBytes += writer.takeCopiedBytes();
    }
  }

  /**
   * Writes a list's value at its parent position. Chunks copy from alternating carry vectors, so a
   * string is copied into the result writer's own buffer at once rather than gathered by range from
   * one source segment.
   */
  private void writeResult(VectorView values, int lane, int position) {
    if (!text || !values.isValid(lane)) {
      resultWriter.copy(values, lane, position);
      return;
    }
    long start = values.utf8Start(lane);
    resultWriter.beginText();
    resultWriter.appendBytes(values.data(), start, (int) (values.utf8End(lane) - start));
    resultWriter.endText(position);
  }

  @Override
  public boolean select(DataChunk chunk) {
    evaluate();
    return Selections.select(result, flat, chunk, description.source());
  }

  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    if (flatChunk != null) {
      flatChunk.close();
    } else {
      result.close();
    }
    resultWriter.close();
    carryWriter.close();
    carryChunk.close();
    for (ValueWriter writer : captureWriters) {
      writer.close();
    }
    elementWriter.close();
    accumulatorWriter.close();
    body.close();
    domain.close();
    list.close();
  }
}
