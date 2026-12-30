package io.github.semyonsinchenko.ladybug4j.processor.scan;

import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.row.ValueForm;
import java.util.List;

/**
 * The columns a to-one extension writes into its bound group: per decoded slot, the vector of the
 * worker's decode chunk it reads and the bound-group vector it writes. {@link #open} starts one
 * bound batch, {@link #scatter} copies decoded rows to bound positions (one loop per slot and form,
 * dispatched once per call), and {@link #close} ends the batch. Only fixed-width, Boolean and
 * internal-ID forms are written; the optimizer marks no other extension to-one.
 *
 * <p>Lifetime: worker-local; borrows the vectors, which the decode and bound chunks own.
 */
final class ToOneColumns {

  private final ValueVector[] sources;
  private final ValueVector[] targets;
  private final ValueForm[] forms;
  private final VectorView[] targetViews;

  ToOneColumns(List<ValueVector> sources, List<ValueVector> targets) {
    if (sources.size() != targets.size()) {
      throw new IllegalArgumentException("one bound-group vector per decoded slot");
    }
    this.sources = sources.toArray(ValueVector[]::new);
    this.targets = targets.toArray(ValueVector[]::new);
    this.forms = new ValueForm[this.sources.length];
    this.targetViews = new VectorView[this.sources.length];
    for (int slot = 0; slot < forms.length; slot++) {
      forms[slot] = writableForm(this.targets[slot].layout());
    }
  }

  /**
   * The form of a to-one column of {@code layout}.
   *
   * @throws IllegalArgumentException for a string or nested layout
   */
  static ValueForm writableForm(VectorLayout layout) {
    ValueForm form = ValueForm.of(layout);
    return switch (form) {
      case FIXED_1, FIXED_2, FIXED_4, FIXED_8, FIXED_16, BOOLEAN, INTERNAL_ID -> form;
      case UTF8, LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
          throw new IllegalArgumentException("a to-one extension writes no " + form + " column");
    };
  }

  /**
   * Opens the bound batch's write window {@code [0, window)} on every bound-group vector; a
   * nullable one starts all valid.
   */
  void open(int window) {
    for (int slot = 0; slot < targets.length; slot++) {
      ValueVector target = targets[slot];
      target.setBaseAndCount(0, window);
      VectorView view = target.openWriteView(0, window);
      view.fillAllValid();
      targetViews[slot] = view;
    }
  }

  /**
   * Copies decoded rows {@code rows[i]} of the current decode batch to bound positions {@code
   * positions[i]}, {@code i < count}.
   */
  void scatter(int[] rows, int[] positions, int count) {
    for (int slot = 0; slot < sources.length; slot++) {
      VectorView source = sources[slot].view();
      VectorView target = targetViews[slot];
      scatterColumn(forms[slot], source, target, rows, positions, count);
      if (source.mayHaveNulls()) {
        copyNulls(source, target, rows, positions, count);
      }
    }
  }

  /** One column of a bound batch: the form is chosen once, then one loop copies its rows. */
  private static void scatterColumn(
      ValueForm form,
      VectorView source,
      VectorView target,
      int[] rows,
      int[] positions,
      int count) {
    switch (form) {
      case FIXED_1 -> copyBytes(source, target, rows, positions, count);
      case FIXED_2 -> copyShorts(source, target, rows, positions, count);
      case FIXED_4 -> copyInts(source, target, rows, positions, count);
      case FIXED_8 -> copyLongs(source, target, rows, positions, count);
      case FIXED_16 -> copyInt128s(source, target, rows, positions, count);
      case BOOLEAN -> copyBooleans(source, target, rows, positions, count);
      case INTERNAL_ID -> copyIds(source, target, rows, positions, count);
      case UTF8, LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
          throw new IllegalStateException("a to-one extension writes no " + form);
    }
  }

  /** Ends the bound batch: the write views are dropped. */
  void close() {
    java.util.Arrays.fill(targetViews, null);
  }

  private static void copyBytes(
      VectorView source, VectorView target, int[] rows, int[] positions, int count) {
    for (int i = 0; i < count; i++) {
      target.setByte(positions[i], source.getByte(rows[i]));
    }
  }

  private static void copyShorts(
      VectorView source, VectorView target, int[] rows, int[] positions, int count) {
    for (int i = 0; i < count; i++) {
      target.setShort(positions[i], source.getShort(rows[i]));
    }
  }

  private static void copyInts(
      VectorView source, VectorView target, int[] rows, int[] positions, int count) {
    for (int i = 0; i < count; i++) {
      target.setInt(positions[i], source.getInt(rows[i]));
    }
  }

  private static void copyLongs(
      VectorView source, VectorView target, int[] rows, int[] positions, int count) {
    for (int i = 0; i < count; i++) {
      target.setLong(positions[i], source.getLong(rows[i]));
    }
  }

  private static void copyInt128s(
      VectorView source, VectorView target, int[] rows, int[] positions, int count) {
    for (int i = 0; i < count; i++) {
      target.setInt128(positions[i], source.int128Low(rows[i]), source.int128High(rows[i]));
    }
  }

  private static void copyBooleans(
      VectorView source, VectorView target, int[] rows, int[] positions, int count) {
    for (int i = 0; i < count; i++) {
      target.setBoolean(positions[i], source.getBoolean(rows[i]));
    }
  }

  private static void copyIds(
      VectorView source, VectorView target, int[] rows, int[] positions, int count) {
    for (int i = 0; i < count; i++) {
      target.setId(positions[i], source.tableIdAt(rows[i]), source.offsetAt(rows[i]));
    }
  }

  private static void copyNulls(
      VectorView source, VectorView target, int[] rows, int[] positions, int count) {
    for (int i = 0; i < count; i++) {
      if (!source.isValid(rows[i])) {
        target.setNull(positions[i]);
      }
    }
  }
}
