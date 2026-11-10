package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;

/**
 * Bounded, borrowed access to one structural kernel operand for one batch: the operand's validated
 * read view and, for a {@code LIST} or {@code FIXED_LIST} operand, the element view and each row's
 * element range. A list's range comes from its validated offsets, a fixed list's from its size; a
 * null row's range is never read by a kernel. A {@code STRUCT} operand exposes its row-aligned
 * field views, and a {@code DENSE_UNION} operand each row's type ID, member row, and member views;
 * a struct or union row's own nullness is its parent validity bit. An extraction kernel reads the
 * one child its bound key selected ({@link #selectChild}), fixed when the evaluator is created. A
 * union operand also carries its member names as UTF-8 bytes in one constant heap segment, built
 * once from the layout, so a tag kernel writes a name without creating a string per row.
 *
 * <p>A whole-value comparison of two structs or unions whose types differ only in their own field
 * or member names reads the right operand under the left operand's layout ({@link #compareAs}), as
 * native compares their values positionally.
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
  private final MemorySegment memberNames;
  private final long[] memberNameStarts;
  private int selected = -1;

  /** The {@link #selected} value of a union tag extraction. */
  private static final int TAG = -2;

  private VectorLayout renamed;
  private VectorView view;
  // The last batch layout found to have the access's shape; batches reuse their layouts.
  private VectorLayout acceptedLayout;
  private VectorView elements;

  /** Access to operands of {@code layout}, fixed for the evaluator's life. */
  public ValueAccess(VectorLayout layout) {
    this.layout = layout;
    this.fixedSize = layout.form() == VectorLayout.Form.FIXED_LIST ? layout.listSize() : -1;
    if (layout.form() == VectorLayout.Form.DENSE_UNION) {
      byte[][] names = new byte[layout.childCount()][];
      int total = 0;
      for (int i = 0; i < names.length; i++) {
        names[i] = layout.names().get(i).getBytes(StandardCharsets.UTF_8);
        total += names[i].length;
      }
      byte[] bytes = new byte[total];
      this.memberNameStarts = new long[names.length + 1];
      for (int i = 0; i < names.length; i++) {
        System.arraycopy(names[i], 0, bytes, (int) memberNameStarts[i], names[i].length);
        memberNameStarts[i + 1] = memberNameStarts[i] + names[i].length;
      }
      this.memberNames = MemorySegment.ofArray(bytes);
    } else {
      this.memberNames = null;
      this.memberNameStarts = null;
    }
  }

  /**
   * Selects a union operand's tag as the extracted value, once at evaluator setup: native {@code
   * UNION_EXTRACT(u, 'tag')} reads field 0, which is the tag, not a member.
   */
  public void selectTag() {
    if (layout.form() != VectorLayout.Form.DENSE_UNION) {
      throw new IllegalStateException("only union operands have a tag");
    }
    selected = TAG;
  }

  /** Whether the extraction reads the union's tag rather than a member. */
  public boolean tagSelected() {
    return selected == TAG;
  }

  /**
   * Selects the struct field or union member an extraction kernel reads, once at evaluator setup.
   *
   * @throws IndexOutOfBoundsException if the operand has no such child
   */
  public void selectChild(int child) {
    if (layout.form() != VectorLayout.Form.STRUCT
        && layout.form() != VectorLayout.Form.DENSE_UNION) {
      throw new IllegalStateException("only struct and union operands have selectable children");
    }
    selected = java.util.Objects.checkIndex(child, layout.childCount());
  }

  /**
   * Selects the field of a list operand's struct elements a {@code properties} kernel reads, once
   * at evaluator setup.
   *
   * @throws IllegalStateException unless the operand is a list of structs
   * @throws IndexOutOfBoundsException if the element has no such field
   */
  public void selectElementChild(int child) {
    if (layout.form() != VectorLayout.Form.LIST
        || layout.child(0).form() != VectorLayout.Form.STRUCT) {
      throw new IllegalStateException("only lists of structs have selectable element fields");
    }
    selected = java.util.Objects.checkIndex(child, layout.child(0).childCount());
  }

  /** The element field view {@link #selectElementChild} selected. */
  public VectorView selectedElementChild() {
    return elements.child(selected);
  }

  /**
   * Reads every bound view under {@code comparedLayout}, a struct or union layout that differs from
   * this operand's only in its own field or member names; set once at evaluator setup.
   */
  public void compareAs(VectorLayout comparedLayout) {
    renamed = comparedLayout;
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
    VectorLayout given = batchView.layout();
    if (given != acceptedLayout && !given.sameShape(layout)) {
      throw new IllegalArgumentException(
          "structural operand " + batchView.layout() + " bound to access of " + layout);
    }
    acceptedLayout = given;
    view = renamed == null ? batchView : batchView.renamed(renamed);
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

  /** The view of the child {@link #selectChild} selected. */
  public VectorView selected() {
    return view.child(selected);
  }

  /** The selected child's index. */
  public int selectedIndex() {
    return selected;
  }

  /** The view of struct field or union member {@code child}. */
  public VectorView child(int child) {
    return view.child(child);
  }

  /** The type ID, which is the member index, of the union at operand row {@code row}. */
  public int tag(int row) {
    return view.typeId(row);
  }

  /** The member-view row the union at operand row {@code row} references. */
  public int memberRow(int row) {
    return view.unionOffset(row);
  }

  /** The UTF-8 bytes of every member name of a union operand, in member order. */
  public MemorySegment memberNames() {
    return memberNames;
  }

  /** The byte offset of member {@code member}'s name in {@link #memberNames}. */
  public long memberNameStart(int member) {
    return memberNameStarts[member];
  }

  /** The byte length of member {@code member}'s name. */
  public int memberNameLength(int member) {
    return (int) (memberNameStarts[member + 1] - memberNameStarts[member]);
  }
}
