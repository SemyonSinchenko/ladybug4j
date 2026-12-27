package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import java.lang.foreign.MemorySegment;

/**
 * The step of staged late materialization (ScanRowFilter) after a stage dropped rows: the slots the
 * stages decoded so far hold values at the stage's rows, and the scan continues at the survivors
 * only. A fixed-width slot moves its survivors' values to the front in place, counted as a {@link
 * CopyReason#COMPACT} copy, which costs one load and store per survivor instead of a second decode;
 * any other decoded slot is marked stale and decodes again at the survivors.
 */
final class DecodedSlotCompaction {

  private DecodedSlotCompaction() {}

  /**
   * Moves the values of every slot marked in {@code current} from rows {@code kept[0, passing)} of
   * the stage's {@code count} rows to rows {@code [0, passing)} and clears the validity of the
   * freed tail; a slot that is not fixed-width is unmarked instead. {@code kept} ascends and {@code
   * kept[i] >= i}, so moving in place never overwrites a later source row.
   */
  static void compact(
      DataChunk output,
      boolean[] current,
      int slots,
      int[] kept,
      int count,
      int passing,
      ScanMetrics metrics) {
    for (int slot = 0; slot < slots; slot++) {
      if (!current[slot]) {
        continue;
      }
      VectorLayout layout = output.vector(slot).layout();
      if (layout.form() != VectorLayout.Form.FIXED_WIDTH) {
        current[slot] = false;
        continue;
      }
      int width = layout.byteWidth();
      VectorView view = output.vector(slot).openWriteView(0, count);
      MemorySegment data = view.data();
      long base = (long) view.base() * width;
      switch (width) {
        case 8 -> moveLongs(data, base, kept, passing);
        case 4 -> moveInts(data, base, kept, passing);
        case 16 -> moveWides(data, base, kept, passing);
        default -> moveBytes(data, base, width, kept, passing);
      }
      if (view.mayHaveNulls()) {
        moveValidity(view, kept, count, passing);
      }
      metrics.recordBytesCopied(CopyReason.COMPACT, (long) passing * width);
    }
  }

  private static void moveLongs(MemorySegment data, long base, int[] kept, int passing) {
    for (int i = 0; i < passing; i++) {
      long from = base + ((long) kept[i] << 3);
      data.set(
          NativeLayouts.LE_LONG, base + ((long) i << 3), data.get(NativeLayouts.LE_LONG, from));
    }
  }

  private static void moveInts(MemorySegment data, long base, int[] kept, int passing) {
    for (int i = 0; i < passing; i++) {
      long from = base + ((long) kept[i] << 2);
      data.set(NativeLayouts.LE_INT, base + ((long) i << 2), data.get(NativeLayouts.LE_INT, from));
    }
  }

  private static void moveWides(MemorySegment data, long base, int[] kept, int passing) {
    for (int i = 0; i < passing; i++) {
      long from = base + ((long) kept[i] << 4);
      long to = base + ((long) i << 4);
      data.set(NativeLayouts.LE_LONG, to, data.get(NativeLayouts.LE_LONG, from));
      data.set(NativeLayouts.LE_LONG, to + 8, data.get(NativeLayouts.LE_LONG, from + 8));
    }
  }

  private static void moveBytes(MemorySegment data, long base, int width, int[] kept, int passing) {
    for (int i = 0; i < passing; i++) {
      MemorySegment.copy(data, base + (long) kept[i] * width, data, base + (long) i * width, width);
    }
  }

  private static void moveValidity(VectorView view, int[] kept, int count, int passing) {
    for (int i = 0; i < passing; i++) {
      if (view.isValid(kept[i])) {
        view.setValid(i);
      } else {
        view.setNull(i);
      }
    }
    for (int i = passing; i < count; i++) {
      view.setNull(i);
    }
  }
}
