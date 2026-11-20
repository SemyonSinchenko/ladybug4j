package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.ScalarImplementation;
import java.lang.foreign.MemorySegment;
import java.util.List;

/**
 * {@code AND} and {@code OR} with three-valued short-circuit (design D2 of change 135.15): the left
 * operand runs over the selected rows, the right operand only over the rows the left left undecided
 * - not false for {@code AND}, not true for {@code OR} - so a right operand that may raise never
 * fails at a row whose result it does not decide. Native {@code v0.22.1} evaluates both operands
 * over every row; this is a recorded divergence.
 *
 * <p>Used only when the right operand may raise ({@link ExpressionDescription#shortCircuits}); an
 * error-free right operand keeps the dense kernel of {@link FunctionExpressionEvaluator}, which may
 * evaluate it at every selected row. The right operand runs by narrowing the row domain's selection
 * to one reusable {@code INDEXED} selection, restored on every path, failures included, as {@link
 * CaseExpressionEvaluator} does; the result is then combined in ascending row order.
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}). The selection is sized once to the domain
 * capacity under the governor; a steady-state batch allocates only view shells.
 */
final class ShortCircuitEvaluator implements ExpressionEvaluator {

  private final ExpressionDescription.Function description;
  private final ExpressionEvaluator left;
  private final ExpressionEvaluator right;

  /** Whether this is an {@code AND}: false decides it; for {@code OR} true decides it. */
  private final boolean and;

  private final DataChunk domain;
  private final DataChunk flatChunk;
  private final ValueVector result;
  private final SelectionVector undecided;
  private final SelectionCursor cursor = new SelectionCursor();
  private boolean closed;

  private ShortCircuitEvaluator(
      ExpressionDescription.Function description,
      ExpressionEvaluator left,
      ExpressionEvaluator right,
      DataChunk domain,
      DataChunk flatChunk,
      ValueVector result,
      SelectionVector undecided) {
    this.description = description;
    this.left = left;
    this.right = right;
    this.and = description.kernel().implementation() == ScalarImplementation.AND;
    this.domain = domain;
    this.flatChunk = flatChunk;
    this.result = result;
    this.undecided = undecided;
  }

  /**
   * Creates the evaluator over already created operand evaluators, which it then owns: on failure
   * the caller still owns and closes them. {@code inputChunks} must include the chunk owning the
   * unflat operands' row domain.
   *
   * @throws IllegalStateException for unflat operands of two factorization domains, a planner
   *     invariant violation
   */
  static ShortCircuitEvaluator create(
      ExpressionDescription.Function description,
      ExpressionEvaluator left,
      ExpressionEvaluator right,
      List<DataChunk> inputChunks,
      MemoryGovernor governor,
      MemoryScope scope) {
    DataChunkState shared = null;
    for (ExpressionEvaluator operand : List.of(left, right)) {
      if (operand.isResultFlat()) {
        continue;
      }
      DataChunkState state = operand.resultVector().state();
      if (shared == null) {
        shared = state;
      } else if (shared != state) {
        throw new IllegalStateException(
            "planner invariant violated: "
                + description.source().renderedText()
                + " reads unflat vectors of two factorization domains");
      }
    }
    VectorLayout layout = NestedVectors.layoutOf(description.logicalType());
    if (shared == null) {
      DataChunk chunk = DataChunk.create(1, governor, scope);
      try {
        chunk.setFlatSingleValue(0);
        chunk.setCount(1);
        ValueVector result = ValueVector.allocate(layout, 1, chunk.state(), governor, scope);
        try {
          chunk.setVector(0, result);
        } catch (RuntimeException | Error failure) {
          result.close();
          throw failure;
        }
        return new ShortCircuitEvaluator(description, left, right, null, chunk, result, null);
      } catch (RuntimeException | Error failure) {
        chunk.close();
        throw failure;
      }
    }
    DataChunk domain = null;
    for (DataChunk chunk : inputChunks) {
      if (chunk.state() == shared) {
        domain = chunk;
        break;
      }
    }
    if (domain == null) {
      throw new IllegalStateException(
          "planner invariant violated: no input chunk owns the row domain of "
              + description.source().renderedText());
    }
    ValueVector result = ValueVector.allocate(layout, shared.capacity(), shared, governor, scope);
    try {
      SelectionVector undecided = SelectionVector.reusable(0, shared.capacity(), governor, scope);
      return new ShortCircuitEvaluator(description, left, right, domain, null, result, undecided);
    } catch (RuntimeException | Error failure) {
      result.close();
      throw failure;
    }
  }

  @Override
  public ValueVector resultVector() {
    return result;
  }

  @Override
  public boolean isResultFlat() {
    return flatChunk != null;
  }

  @Override
  public DataChunk ownedResultChunk() {
    return flatChunk;
  }

  @Override
  public void evaluate() {
    // Nothing of a previous batch stays published while this batch's operands may still fail.
    result.setBaseAndCount(0, 0);
    left.evaluate();
    VectorView leftView = left.resultVector().view();
    if (left.isResultFlat()) {
      evaluateAfterFlatLeft(leftView, flatRow(left));
      return;
    }
    SelectionVector original = domain.state().selection();
    int undecidedCount = collectUndecided(original, leftView);
    if (undecidedCount > 0) {
      if (undecidedCount == original.selectedCount()) {
        right.evaluate();
      } else {
        try {
          domain.setSelection(undecided);
          right.evaluate();
        } finally {
          domain.setSelection(original);
        }
      }
    }
    VectorView rightView = undecidedCount > 0 ? right.resultVector().view() : null;
    int rightFlatRow = undecidedCount > 0 && right.isResultFlat() ? flatRow(right) : -1;
    int lastPosition = original.lastPosition();
    result.resetForBatch(lastPosition + 1);
    result.setBaseAndCount(0, lastPosition + 1);
    VectorView out = result.openWriteView(0, result.count());
    cursor.reset(original);
    for (int position = cursor.next(); position >= 0; position = cursor.next()) {
      int rightRow = rightFlatRow >= 0 ? rightFlatRow : position;
      write(out, position, leftView, position, rightView, rightRow);
    }
  }

  /**
   * Writes the positions of {@code original} that {@code leftView} leaves undecided into {@link
   * #undecided} and returns their count.
   */
  private int collectUndecided(SelectionVector original, VectorView leftView) {
    MemorySegment positions = undecided.beginOwnedIndexed((int) original.selectedCount());
    int count = 0;
    cursor.reset(original);
    for (int position = cursor.next(); position >= 0; position = cursor.next()) {
      if (!decides(leftView, position)) {
        positions.set(NativeLayouts.LE_INT, (long) count++ << 2, position);
      }
    }
    undecided.publishOwnedIndexed(count, original.domainCount());
    return count;
  }

  /** A flat left operand decides every row or none. */
  private void evaluateAfterFlatLeft(VectorView leftView, int leftRow) {
    boolean decided = decides(leftView, leftRow);
    if (!decided) {
      right.evaluate();
    }
    VectorView rightView = decided ? null : right.resultVector().view();
    if (flatChunk != null) {
      result.resetForBatch(1);
      result.setBaseAndCount(0, 1);
      write(result.openWriteView(0, 1), 0, leftView, leftRow, rightView, flatRow(right));
      return;
    }
    SelectionVector selection = result.state().selection();
    int lastPosition = selection.lastPosition();
    result.resetForBatch(lastPosition + 1);
    result.setBaseAndCount(0, lastPosition + 1);
    VectorView out = result.openWriteView(0, result.count());
    boolean rightFlat = !decided && right.isResultFlat();
    int rightFlatRow = rightFlat ? flatRow(right) : -1;
    cursor.reset(selection);
    for (int position = cursor.next(); position >= 0; position = cursor.next()) {
      write(out, position, leftView, leftRow, rightView, rightFlat ? rightFlatRow : position);
    }
  }

  /**
   * Whether the left value at {@code row} decides the result: a valid false for {@code AND}, a
   * valid true for {@code OR}.
   */
  private boolean decides(VectorView view, int row) {
    return view.isValid(row) && view.getBoolean(row) != and;
  }

  /**
   * Writes the three-valued result at {@code position}: the left value when it decides, else the
   * combination with the right value, which is then evaluated at {@code rightRow}.
   */
  private void write(
      VectorView out,
      int position,
      VectorView leftView,
      int leftRow,
      VectorView rightView,
      int rightRow) {
    if (decides(leftView, leftRow)) {
      out.setValid(position);
      out.setBoolean(position, !and);
      return;
    }
    boolean leftValid = leftView.isValid(leftRow);
    boolean rightValid = rightView.isValid(rightRow);
    if (rightValid && rightView.getBoolean(rightRow) != and) {
      // The right value decides: false for AND, true for OR.
      out.setValid(position);
      out.setBoolean(position, !and);
    } else if (leftValid && rightValid) {
      out.setValid(position);
      out.setBoolean(position, and);
    } else {
      out.setNull(position);
    }
  }

  /** The selected position of a flat evaluator's one value. */
  private static int flatRow(ExpressionEvaluator evaluator) {
    return evaluator.resultVector().state().selection().lastPosition();
  }

  @Override
  public boolean select(DataChunk chunk) {
    evaluate();
    return Selections.select(result, flatChunk != null, chunk, description.source());
  }

  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    right.close();
    left.close();
    if (flatChunk != null) {
      flatChunk.close();
      return;
    }
    undecided.close();
    result.close();
  }
}
