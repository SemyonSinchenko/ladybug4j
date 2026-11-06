package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;

/**
 * The borrowed output cursor of a structural kernel producing {@code DENSE_UNION} values, such as
 * {@code UNION_VALUE}: it writes the result vector's rows in ascending position order, appending
 * each row's active value to the end of its member's child domain, so type IDs and member offsets
 * are canonical. A null row, and every row the selection skips, is a null union referencing an
 * appended null member-zero value, the dense-union null invariant, written by the shared
 * placeholder path. A valid row keeps its member value's own null.
 *
 * <p>Member movement composes the shared {@link NestedValues} child copy over the output layout.
 * Member domains grow geometrically under the governor; capacity reached in an earlier batch is
 * reused.
 *
 * <p>Protocol per batch: {@link #bind}, then for each written position in ascending order {@link
 * #write} or {@link #setNull}; then {@link #finish}. A failure between those calls leaves the
 * vector to the caller, which resets it.
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}): one writer per evaluator, closed with it. It
 * holds the bound vector only between {@link #bind} and {@link #finish}. Not thread-safe.
 */
public final class UnionWriter implements AutoCloseable {

  private final VectorLayout layout;
  private final NestedValues copies;
  private ValueVector target;
  private VectorView out;
  private int next;
  private long copiedBytes;

  /** A writer of {@code layout} values, a {@code DENSE_UNION} layout. */
  public UnionWriter(VectorLayout layout, MemoryGovernor governor) {
    if (layout.form() != VectorLayout.Form.DENSE_UNION) {
      throw new IllegalArgumentException("a union writer needs a dense-union layout: " + layout);
    }
    this.layout = layout;
    this.copies = new NestedValues(layout, governor);
  }

  /** The output layout. */
  public VectorLayout layout() {
    return layout;
  }

  /**
   * Binds the batch's result vector, reset and windowed to {@code [0, count)} at base zero.
   *
   * @throws IllegalArgumentException for a vector of another layout or a nonzero base
   */
  public void bind(ValueVector result) {
    if (!result.layout().equals(layout) || result.base() != 0) {
      throw new IllegalArgumentException("union writer of " + layout + " bound to " + result);
    }
    target = result;
    out = result.openWriteView(0, result.count());
    next = 0;
    copiedBytes = 0;
  }

  /**
   * Writes the valid union at {@code position} whose active member {@code member} holds {@code
   * source}'s row, null included, after placeholders for every skipped row before it.
   */
  public void write(int member, ValueAccess source, int row, int position) {
    fillTo(position);
    ValueVector values = target.child(member);
    int start = values.count();
    target.ensureChildCapacity(member, Math.addExact(start, 1));
    values.setBaseAndCount(0, start + 1);
    copiedBytes += copies.writeChildRange(0, member, source.view(), row, 1, values, start);
    // Member growth replaces only the member's buffers; the write view's type IDs, offsets, and
    // parent validity stay the result vector's own.
    out.setUnionRow(position, member, start);
    out.setValid(position);
    next = position + 1;
  }

  /** Writes a null union at {@code position}, after placeholders for every skipped row. */
  public void setNull(int position) {
    fillTo(position + 1);
  }

  /** Writes placeholders for the rows after the last written one; the batch is then complete. */
  public void finish() {
    fillTo(target.count());
    target = null;
    out = null;
  }

  /** The descendant bytes copied since the last {@link #bind} or take; resets the count. */
  public long takeCopiedBytes() {
    long copied = copiedBytes;
    copiedBytes = 0;
    return copied;
  }

  @Override
  public void close() {
    target = null;
    out = null;
    copies.close();
  }

  /** Null union placeholder rows {@code [next, end)}, each referencing a null member-zero value. */
  private void fillTo(int end) {
    if (end > next) {
      copies.appendPlaceholders(target, next, end - next);
      next = end;
    }
  }
}
