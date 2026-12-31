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
import io.github.semyonsinchenko.ladybug4j.function.kernel.ListDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ListWriter;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ValueWriter;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import java.util.List;
import java.util.concurrent.CancellationException;

/**
 * Native {@code ListLambdaEvaluator} ({@code src/expression_evaluator/lambda_evaluator.cpp}) for
 * {@code LIST_TRANSFORM}, {@code LIST_FILTER} and the quantifiers {@code ALL}, {@code ANY}, {@code
 * NONE} and {@code SINGLE}: the lambda body runs in the list's element domain, in bounded child
 * batches, through ordinary evaluators and their generated kernels.
 *
 * <p>Per batch, the selected parent rows are traversed in ascending order and their elements are
 * gathered, in order, into the child domain: the lambda variable's vector holds the elements, and
 * every captured value, a parent-domain input or an enclosing lambda's variable the body reads,
 * holds each element's own parent value. When the child batch is full, and at the end, the body
 * evaluates once over it, and each element's result is appended to its parent's output list: the
 * body value for a transform, the element itself for a valid {@code true} filter predicate. A
 * quantifier counts each parent's valid {@code true} predicates instead and, when the parent's list
 * closes, writes the {@code BOOL} its definition ({@link ListDefinitions}) gives for the count and
 * the list size, as native {@code execQuantifierFunc}. A parent list may span several child
 * batches; a null parent stays null and an empty one empty (a quantifier over it compares a zero
 * count with a zero size). Cancellation is checked before every child batch.
 *
 * <p>Errors: the body's first error in element order, which is parent order, is reported with the
 * body's source and the failing element's parent row; the batch's result is then unpublished.
 *
 * <p>Lifetime: worker-local; owns the child domain chunk, its capture vectors, the writers and
 * scratch, and its child evaluators, all allocated once at creation and closed exactly once.
 */
public final class ListLambdaEvaluator implements ExpressionEvaluator {

  /**
   * Child batch size: the native default vector capacity. The child domain is the evaluator's own
   * chunk, independent of the execution vector capacity of the parent batch.
   */
  static final int CHILD_BATCH = 2048;

  private static final int EVENT_CAPACITY = CHILD_BATCH + 64;

  private final ExpressionDescription.ListLambda description;
  private final ExpressionEvaluator list;
  private final ExpressionEvaluator body;
  private final DataChunk domain;
  private final ValueVector parameter;
  private final ValueVector[] captures;
  private final ValueVector[] captureSources;
  private final boolean[] captureFlat;
  private final ValueWriter parameterWriter;
  private final ValueWriter[] captureWriters;
  private final ListWriter output;
  private final DataChunk flatChunk;
  private final ValueVector result;
  private final boolean flat;
  private final boolean listFlat;
  // A quantifier's implementation and its per-parent-position true counts and list sizes, sized
  // to the result capacity; null for a transform or filter.
  private final ScalarImplementation quantifier;
  private final int[] trueCounts;
  private final int[] nullCounts;
  private final int[] listSizes;
  private final SelectionCursor cursor = new SelectionCursor();
  // Child batch: the element row and parent position of each gathered element.
  private final int[] elementRows = new int[CHILD_BATCH];
  private final int[] parentPositions = new int[CHILD_BATCH];
  private final int[] keep = new int[CHILD_BATCH];
  // Parent events in traversal order: position, elements in this batch, and flags.
  private final int[] eventPositions = new int[EVENT_CAPACITY];
  private final int[] eventCounts = new int[EVENT_CAPACITY];
  private final byte[] eventFlags = new byte[EVENT_CAPACITY];
  private int pending;
  private int events;
  // Bytes copied into the child domain and the output in the current batch.
  private long copiedBytes;
  private final MemoryMetrics metrics;
  private VectorView elements;
  private boolean closed;

  private static final byte NULL_PARENT = 1;
  private static final byte OPENS = 2;
  private static final byte CLOSES = 4;

  private ListLambdaEvaluator(Parts parts) {
    this.description = parts.description;
    this.list = parts.list;
    this.body = parts.body;
    this.domain = parts.domain;
    this.parameter = parts.parameter;
    this.captures = parts.captures;
    this.captureSources = parts.captureSources;
    this.captureFlat = parts.captureFlat;
    this.parameterWriter = parts.parameterWriter;
    this.captureWriters = parts.captureWriters;
    this.output = parts.output;
    this.flatChunk = parts.flatChunk;
    this.result = parts.result;
    this.flat = parts.flatChunk != null;
    this.listFlat = list.isResultFlat();
    this.metrics = parts.metrics;
    ScalarImplementation implementation = description.overload().scalarImplementation();
    this.quantifier = implementation.isQuantifier() ? implementation : null;
    this.trueCounts = quantifier == null ? null : new int[result.capacity()];
    this.nullCounts = quantifier == null ? null : new int[result.capacity()];
    this.listSizes = quantifier == null ? null : new int[result.capacity()];
  }

  /** The parts created by {@link ExpressionEvaluators}, in creation order for cleanup. */
  static final class Parts {
    ExpressionDescription.ListLambda description;
    ExpressionEvaluator list;
    ExpressionEvaluator body;
    DataChunk domain;
    ValueVector parameter;
    ValueVector[] captures;
    ValueVector[] captureSources;
    boolean[] captureFlat;
    ValueWriter parameterWriter;
    ValueWriter[] captureWriters;
    ListWriter output;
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
      if (output != null) {
        output.close();
      }
      if (captureWriters != null) {
        for (ValueWriter writer : captureWriters) {
          if (writer != null) {
            writer.close();
          }
        }
      }
      if (parameterWriter != null) {
        parameterWriter.close();
      }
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
  }

  /**
   * Allocates the child domain of {@code parts.description}'s elements: the variable's vector in
   * slot 0 and one vector per captured source in slots 1 onward; the caller builds the body over it
   * afterwards.
   */
  static void allocateDomain(
      Parts parts, List<LogicalType> captureTypes, MemoryGovernor governor, MemoryScope scope) {
    LogicalType element = CastRules.elementType(parts.description.list().logicalType());
    parts.metrics = governor.metrics();
    parts.domain = DataChunk.create(CHILD_BATCH, governor, scope);
    parts.domain.setUnflat();
    VectorLayout elementLayout = NestedVectors.layoutOf(element);
    parts.parameter =
        ValueVector.allocate(elementLayout, CHILD_BATCH, parts.domain.state(), governor, scope);
    parts.domain.setVector(0, parts.parameter);
    parts.parameterWriter = new ValueWriter(elementLayout, CHILD_BATCH, governor);
    parts.captures = new ValueVector[captureTypes.size()];
    parts.captureWriters = new ValueWriter[captureTypes.size()];
    for (int i = 0; i < captureTypes.size(); i++) {
      VectorLayout layout = NestedVectors.layoutOf(captureTypes.get(i));
      parts.captures[i] =
          ValueVector.allocate(layout, CHILD_BATCH, parts.domain.state(), governor, scope);
      parts.domain.setVector(i + 1, parts.captures[i]);
      parts.captureWriters[i] = new ValueWriter(layout, CHILD_BATCH, governor);
    }
  }

  /**
   * Allocates the result in the parent domain, the first unflat one among the list and the
   * captures, or in an owned one-row flat chunk, and completes the evaluator.
   *
   * @throws IllegalStateException if the list and a capture read unflat vectors of two
   *     factorization domains, a planner invariant violation
   */
  static ListLambdaEvaluator complete(Parts parts, MemoryGovernor governor, MemoryScope scope) {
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
    // A quantifier writes one BOOL per parent and needs no list output cursor.
    if (!parts.description.quantifier()) {
      parts.output = new ListWriter(layout, governor);
    }
    if (shared != null) {
      parts.result = ValueVector.allocate(layout, shared.capacity(), shared, governor, scope);
    } else {
      parts.flatChunk = DataChunk.create(1, governor, scope);
      parts.flatChunk.setFlatSingleValue(0);
      parts.flatChunk.setCount(1);
      parts.result = ValueVector.allocate(layout, 1, parts.flatChunk.state(), governor, scope);
      parts.flatChunk.setVector(0, parts.result);
    }
    return new ListLambdaEvaluator(parts);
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
      if (output != null) {
        output.bind(result);
      }
      pending = 0;
      events = 0;
      copiedBytes = 0;
      cursor.reset(selection);
      for (int position = cursor.next(); position >= 0; position = cursor.next()) {
        int row = listFlat ? listRow : position;
        if (!view.isValid(row)) {
          reserveEvent();
          event(position, 0, NULL_PARENT);
          continue;
        }
        int start = view.listStart(row);
        int size = view.listEnd(row) - start;
        byte flags = OPENS;
        int done = 0;
        do {
          reserveEvent();
          int take = Math.min(size - done, CHILD_BATCH - pending);
          for (int i = 0; i < take; i++) {
            elementRows[pending + i] = start + done + i;
            parentPositions[pending + i] = position;
          }
          pending += take;
          done += take;
          if (done == size) {
            flags |= CLOSES;
          }
          event(position, take, flags);
          flags = 0;
          if (pending == CHILD_BATCH) {
            flush();
          }
        } while (done < size);
      }
      flush();
      if (output != null) {
        output.finish();
        copiedBytes += output.takeCopiedBytes();
      }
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

  /** Flushes before the event arrays overflow, so every gathered element has its event. */
  private void reserveEvent() {
    if (events == EVENT_CAPACITY) {
      flush();
    }
  }

  private void event(int position, int count, byte flags) {
    eventPositions[events] = position;
    eventCounts[events] = count;
    eventFlags[events] = flags;
    events++;
  }

  /** Evaluates the body over the gathered elements and writes the pending parent events. */
  private void flush() {
    if (events == 0) {
      return;
    }
    if (Thread.currentThread().isInterrupted()) {
      throw new CancellationException(
          "list lambda "
              + description.source().renderedText()
              + " cancelled between child batches");
    }
    int count = pending;
    if (count > 0) {
      fillDomain(count);
      try {
        body.evaluate();
      } catch (ExpressionEvaluationException failure) {
        int element = Math.min(Math.max(failure.row(), 0), count - 1);
        throw new ExpressionEvaluationException(
            failure.source(), parentPositions[element], failure.failure());
      }
    }
    VectorView values = count > 0 ? body.resultVector().view() : null;
    boolean bodyFlat = body.isResultFlat();
    int fixedRow =
        bodyFlat && count > 0 ? body.resultVector().state().selection().lastPosition() : 0;
    VectorView kept = count > 0 ? parameter.view() : null;
    if (quantifier != null) {
      countQuantified(values, bodyFlat, fixedRow);
      pending = 0;
      events = 0;
      return;
    }
    int element = 0;
    for (int e = 0; e < events; e++) {
      int position = eventPositions[e];
      byte flags = eventFlags[e];
      if ((flags & NULL_PARENT) != 0) {
        output.setNull(position);
        continue;
      }
      if ((flags & OPENS) != 0) {
        output.begin(position);
      }
      int n = eventCounts[e];
      if (n > 0) {
        if (description.filter()) {
          int k = 0;
          for (int i = element; i < element + n; i++) {
            int row = bodyFlat ? fixedRow : i;
            if (values.isValid(row) && values.getBoolean(row)) {
              keep[k++] = i;
            }
          }
          output.appendPositions(kept, keep, k);
        } else if (bodyFlat) {
          for (int i = 0; i < n; i++) {
            keep[i] = fixedRow;
          }
          output.appendPositions(values, keep, n);
        } else {
          output.appendElements(values, element, n);
        }
        element += n;
      }
      if ((flags & CLOSES) != 0) {
        output.end(position);
      }
    }
    pending = 0;
    events = 0;
  }

  /**
   * The quantifier form of the pending events: each element's valid {@code true} and null predicate
   * counts for its parent, and a closing parent gets the quantifier's three-valued {@code BOOL} of
   * its counts and size.
   */
  private void countQuantified(VectorView values, boolean bodyFlat, int fixedRow) {
    int element = 0;
    for (int e = 0; e < events; e++) {
      int position = eventPositions[e];
      byte flags = eventFlags[e];
      if ((flags & NULL_PARENT) != 0) {
        result.setNull(position);
        continue;
      }
      if ((flags & OPENS) != 0) {
        trueCounts[position] = 0;
        nullCounts[position] = 0;
        listSizes[position] = 0;
      }
      int n = eventCounts[e];
      int trues = 0;
      int nulls = 0;
      for (int i = element; i < element + n; i++) {
        int row = bodyFlat ? fixedRow : i;
        if (!values.isValid(row)) {
          nulls++;
        } else if (values.getBoolean(row)) {
          trues++;
        }
      }
      trueCounts[position] += trues;
      nullCounts[position] += nulls;
      listSizes[position] += n;
      element += n;
      if ((flags & CLOSES) != 0) {
        long parentTrues = trueCounts[position];
        long parentNulls = nullCounts[position];
        long size = listSizes[position];
        if (known(quantifier, parentTrues, parentNulls, size)) {
          result.setNonNull(position);
          result.setBoolean(position, quantify(quantifier, parentTrues, parentNulls, size));
        } else {
          result.setNull(position);
        }
      }
    }
  }

  /** The quantifier's definition over a parent's true and null counts and list size. */
  private static boolean quantify(
      ScalarImplementation quantifier, long trues, long nulls, long size) {
    if (quantifier == ScalarImplementation.QUANTIFIER_ALL) {
      return ListDefinitions.all(trues, nulls, size);
    }
    if (quantifier == ScalarImplementation.QUANTIFIER_ANY) {
      return ListDefinitions.any(trues, nulls, size);
    }
    return quantifier == ScalarImplementation.QUANTIFIER_NONE
        ? ListDefinitions.none(trues, nulls, size)
        : ListDefinitions.single(trues, nulls, size);
  }

  /** Whether the quantifier's value is known, so the result is not null. */
  private static boolean known(ScalarImplementation quantifier, long trues, long nulls, long size) {
    if (quantifier == ScalarImplementation.QUANTIFIER_ALL) {
      return ListDefinitions.allKnown(trues, nulls, size);
    }
    if (quantifier == ScalarImplementation.QUANTIFIER_ANY) {
      return ListDefinitions.anyKnown(trues, nulls, size);
    }
    return quantifier == ScalarImplementation.QUANTIFIER_NONE
        ? ListDefinitions.noneKnown(trues, nulls, size)
        : ListDefinitions.singleKnown(trues, nulls, size);
  }

  /** Copies the pending elements and their parents' captured values into the child domain. */
  private void fillDomain(int count) {
    domain.reset(count);
    domain.selectAll(count);
    parameter.setBaseAndCount(0, count);
    parameterWriter.bind(parameter);
    for (int i = 0; i < count; i++) {
      parameterWriter.copy(elements, elementRows[i], i);
    }
    parameterWriter.finish();
    copiedBytes += parameterWriter.takeCopiedBytes();
    for (int c = 0; c < captures.length; c++) {
      ValueVector source = captureSources[c];
      VectorView sourceView = source.view();
      int fixed = captureFlat[c] ? source.state().selection().lastPosition() : -1;
      ValueVector target = captures[c];
      target.setBaseAndCount(0, count);
      ValueWriter writer = captureWriters[c];
      writer.bind(target);
      for (int i = 0; i < count; i++) {
        writer.copy(sourceView, fixed >= 0 ? fixed : parentPositions[i], i);
      }
      writer.finish();
      copiedBytes += writer.takeCopiedBytes();
    }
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
    if (output != null) {
      output.close();
    }
    for (ValueWriter writer : captureWriters) {
      writer.close();
    }
    parameterWriter.close();
    body.close();
    domain.close();
    list.close();
  }
}
