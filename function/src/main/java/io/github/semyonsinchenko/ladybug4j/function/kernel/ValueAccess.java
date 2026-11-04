package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;

/**
 * Bounded, borrowed access to one structural kernel operand for one batch: the operand's validated
 * read view and, for a {@code LIST} or {@code FIXED_LIST} operand, the element view and each row's
 * element range. A list's range comes from its validated offsets, a fixed list's from its size; a
 * null row's range is never read by a kernel.
 *
 * <p>The evaluator owns one access per operand, resolved once from the operand's complete layout,
 * and rebinds it to the operand's view once per batch; per-value definitions receive it with a
 * primitive row. It retains no vector, segment, or lease beyond the batch.
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}), borrow-only; never stored in generated classes
 * or caches. Not thread-safe.
 */
public final class ValueAccess {

  private final VectorLayout layout;
  private final int fixedSize;
  private VectorView view;
  private VectorView elements;

  /** Access to operands of {@code layout}, fixed for the evaluator's life. */
  public ValueAccess(VectorLayout layout) {
    this.layout = layout;
    this.fixedSize = layout.form() == VectorLayout.Form.FIXED_LIST ? layout.listSize() : -1;
  }

  /** The operand layout. */
  public VectorLayout layout() {
    return layout;
  }

  /**
   * Binds the batch's view of the operand.
   *
   * @throws IllegalArgumentException if the view's layout differs from the access's
   */
  public void bind(VectorView batchView) {
    if (!batchView.layout().sameShape(layout)) {
      throw new IllegalArgumentException(
          "structural operand " + batchView.layout() + " bound to access of " + layout);
    }
    view = batchView;
    elements = layout.isNested() && batchView.childCount() > 0 ? batchView.child(0) : null;
  }

  /** Drops the batch's view. */
  public void unbind() {
    view = null;
    elements = null;
  }

  /** The operand's view. */
  public VectorView view() {
    return view;
  }

  /** The element view of a list or fixed-list operand. */
  public VectorView elements() {
    return elements;
  }

  /** The first element-view row of the list at operand row {@code row}. */
  public int start(int row) {
    return fixedSize < 0 ? view.listStart(row) : row * fixedSize;
  }

  /** The number of elements of the list at operand row {@code row}. */
  public int size(int row) {
    return fixedSize < 0 ? view.listEnd(row) - view.listStart(row) : fixedSize;
  }

  /** Whether element-view row {@code element} is valid. */
  public boolean elementValid(int element) {
    return elements.isValid(element);
  }
}
