package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.row.FixedWidthValues;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;
import java.util.Arrays;

/**
 * The borrowed output cursor of a structural kernel producing {@code STRUCT} values, such as {@code
 * STRUCT_PACK}: it writes the result vector's rows in ascending position order, each field from its
 * own source row, so every field child stays row-aligned with the parent. Rows the selection skips,
 * before the next written row or after the last one, become null placeholder rows with aligned null
 * or empty fields.
 *
 * <p>Field movement composes the shared {@link NestedValues} child copy over the output layout, so
 * nested fields, strings, Booleans, and internal IDs move exactly as every other nested copy does.
 * A field keeps its source's null: a packed struct is valid with null fields.
 *
 * <p>Protocol per batch: {@link #bind}, then for each written position in ascending order either
 * {@link #begin}, one {@link #writeField} per field, and {@link #end}, or {@link #setNull}; then
 * {@link #finish}. A failure between those calls leaves the vector to the caller, which resets it.
 *
 * <p>Lifetime: worker-local ({@code WORKER_LOCAL}): one writer per evaluator, closed with it. It
 * holds the bound vector only between {@link #bind} and {@link #finish}. Not thread-safe.
 */
public final class StructWriter implements AutoCloseable {

  private final VectorLayout layout;
  private final int idField;
  private final NestedValues copies;

  /**
   * Per field, the byte width of a flat fixed-width child (1, 2, 4, 8 or 16), whose value is copied
   * directly into a per-batch child view; 0 for every other child, which takes the shared nested
   * copy.
   */
  private final int[] fixedWidths;

  /** Per field, whether the child layout carries validity. */
  private final boolean[] nullableFields;

  /** Per field, the bound child's write view for a fixed-width field; else null. */
  private final VectorView[] fieldViews;

  private ValueVector target;
  private VectorView out;
  private int next;
  private long copiedBytes;

  /** A writer of {@code layout} values, a {@code STRUCT} layout. */
  public StructWriter(VectorLayout layout, MemoryGovernor governor) {
    this(layout, -1, governor);
  }

  /**
   * A writer of node or relationship values of {@code layout}, whose field {@code idField} is the
   * value's {@code _ID}: 0 for a node, 3 for a relationship; -1 for a plain struct.
   */
  public StructWriter(VectorLayout layout, int idField, MemoryGovernor governor) {
    if (layout.form() != VectorLayout.Form.STRUCT) {
      throw new IllegalArgumentException("a struct writer needs a struct layout: " + layout);
    }
    if (idField < -1 || idField >= layout.children().size()) {
      throw new IllegalArgumentException("no _ID field " + idField + " in " + layout);
    }
    this.layout = layout;
    this.idField = idField;
    this.copies = new NestedValues(layout, governor);
    int fields = layout.children().size();
    this.fixedWidths = new int[fields];
    this.nullableFields = new boolean[fields];
    this.fieldViews = new VectorView[fields];
    for (int f = 0; f < fields; f++) {
      VectorLayout child = layout.children().get(f);
      if (child.form() == VectorLayout.Form.FIXED_WIDTH) {
        fixedWidths[f] = child.byteWidth();
      }
      nullableFields[f] = child.nullable();
    }
  }

  /** The {@code _ID} field of a node or relationship value, or -1 for a plain struct. */
  public int idField() {
    return idField;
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
      throw new IllegalArgumentException("struct writer of " + layout + " bound to " + result);
    }
    target = result;
    out = result.openWriteView(0, result.count());
    for (int f = 0; f < fixedWidths.length; f++) {
      if (fixedWidths[f] != 0) {
        ValueVector child = result.child(f);
        fieldViews[f] = child.openWriteView(0, child.count());
      }
    }
    next = 0;
    copiedBytes = 0;
  }

  /** Starts the struct at {@code position}, after placeholders for every skipped row before it. */
  public void begin(int position) {
    fillTo(position);
  }

  /** Writes field {@code field} of the struct at {@code position} from {@code source}'s row. */
  public void writeField(int field, ValueAccess source, int row, int position) {
    int width = fixedWidths[field];
    VectorView in = source.view();
    if (width != 0
        && in.layout().form() == VectorLayout.Form.FIXED_WIDTH
        && in.layout().byteWidth() == width) {
      writeFixedField(field, width, in, row, position);
      return;
    }
    copiedBytes += copies.writeChildRange(0, field, in, row, 1, target.child(field), position);
  }

  /**
   * One flat fixed-width field value, as the shared nested copy writes it: the value's bytes and,
   * for a nullable child, the source row's validity.
   */
  private void writeFixedField(int field, int width, VectorView in, int row, int position) {
    VectorView child = fieldViews[field];
    switch (width) {
      case 1 -> FixedWidthValues.copyVectorByte(in, row, child, position);
      case 2 -> FixedWidthValues.copyVectorShort(in, row, child, position);
      case 4 -> FixedWidthValues.copyVectorInt(in, row, child, position);
      case 8 -> FixedWidthValues.copyVectorLong(in, row, child, position);
      case 16 -> FixedWidthValues.copyVectorInt128(in, row, child, position);
      default -> throw new IllegalStateException("fixed-width field of " + width + " bytes");
    }
    copiedBytes += width;
    if (nullableFields[field]) {
      if (in.isValid(row)) {
        child.setValid(position);
      } else {
        child.setNull(position);
      }
      copiedBytes += 1;
    }
  }

  /** Ends the struct at {@code position} as a valid value. */
  public void end(int position) {
    out.setValid(position);
    next = position + 1;
  }

  /** Writes a null at {@code position}, after placeholders for every skipped row before it. */
  public void setNull(int position) {
    fillTo(position + 1);
  }

  /** Writes placeholders for the rows after the last written one; the batch is then complete. */
  public void finish() {
    fillTo(target.count());
    target = null;
    out = null;
    Arrays.fill(fieldViews, null);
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
    Arrays.fill(fieldViews, null);
    copies.close();
  }

  /** Null placeholder rows {@code [next, end)} with aligned null or empty fields. */
  private void fillTo(int end) {
    if (end > next) {
      copies.appendPlaceholders(target, next, end - next);
      next = end;
    }
  }
}
