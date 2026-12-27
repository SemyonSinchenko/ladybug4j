package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionWriter;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.HeapScratch;
import java.lang.foreign.MemorySegment;

/**
 * A reusable copy of one chunk's selection: its form, domain, positions (and bitmask words), so an
 * operator that rewrites the selection can restore the child's selection exactly before pulling the
 * child again, as native {@code saveSelVector}/{@code restoreSelVector} do. {@code ALL} is saved in
 * O(1) as its start and count; {@code INDEXED} copies O(selected) positions and {@code BITMASK}
 * copies O(words). Buffers grow once per save to the selection saved, at most the chunk capacity.
 *
 * <p>Lifetime: one worker for one task ({@code WORKER_LOCAL}); callers create it once in their
 * operator's local state and reuse it for every batch. The buffers are heap scratch, so {@link
 * #restore(DataChunk)} is the only operation with an effect and no close is needed.
 */
public final class SavedSelection {

  private final int capacity;
  private int[] positions = HeapScratch.emptyInts();
  private long[] words = HeapScratch.emptyLongs();
  private SelectionForm form;
  private int domain;
  private int selected;
  private int start;
  // The number of saves so far; a reader of the saved positions compares it to detect a new run.
  private int saves;

  /**
   * A saved selection for chunks of at most {@code capacity} rows.
   *
   * @throws IllegalArgumentException if {@code capacity} is negative
   */
  public SavedSelection(int capacity) {
    if (capacity < 0) {
      throw new IllegalArgumentException("negative capacity: " + capacity);
    }
    this.capacity = capacity;
  }

  /** Copies the chunk's current selection. */
  public void save(DataChunk chunk) {
    saves++;
    SelectionVector selection = chunk.state().selection();
    form = selection.form();
    domain = selection.domainCount();
    selected = (int) selection.selectedCount();
    switch (form) {
      case ALL -> {
        start = selection.start();
        // No copy: position(i) is start + i and restore(DataChunk) knows the ALL form.
      }
      case INDEXED -> {
        positions = HeapScratch.ensure(positions, selected, capacity);
        MemorySegment in = selection.positionsSegment();
        for (int i = 0; i < selected; i++) {
          positions[i] = in.get(NativeLayouts.LE_INT, (long) i << 2);
        }
      }
      case BITMASK -> {
        positions = HeapScratch.ensure(positions, selected, capacity);
        MemorySegment in = selection.bitmaskWords();
        int count = 0;
        int wordCount = (domain + 63) >>> 6;
        words = HeapScratch.ensure(words, wordCount, (capacity + 63) >>> 6);
        for (int w = 0; w < wordCount; w++) {
          long word = in.get(NativeLayouts.LE_LONG, (long) w << 3);
          words[w] = word;
          while (word != 0) {
            positions[count++] = (w << 6) + Long.numberOfTrailingZeros(word);
            word &= word - 1;
          }
        }
      }
    }
  }

  /** The number of saves so far, wrapping; it changes with every {@link #save(DataChunk)}. */
  public int saves() {
    return saves;
  }

  /** The number of saved selected positions. */
  public int selected() {
    return selected;
  }

  /**
   * The {@code index}-th saved selected position.
   *
   * @throws IndexOutOfBoundsException if {@code index} is outside {@code [0, selected())}
   */
  public int position(int index) {
    if (index < 0 || index >= selected) {
      throw new IndexOutOfBoundsException("position " + index + " outside [0, " + selected + ")");
    }
    return form == SelectionForm.ALL ? start + index : positions[index];
  }

  /** Reinstalls the saved selection on {@code chunk} in its original form. */
  public void restore(DataChunk chunk) {
    switch (form) {
      case ALL -> chunk.selectRange(start, selected);
      case INDEXED -> writeIndexed(chunk);
      case BITMASK -> {
        SelectionWriter writer = chunk.selectionWriter();
        MemorySegment out = writer.beginBitmask(domain);
        int wordCount = (domain + 63) >>> 6;
        for (int w = 0; w < wordCount; w++) {
          out.set(NativeLayouts.LE_LONG, (long) w << 3, words[w]);
        }
        writer.publishBitmask();
      }
    }
  }

  /** Writes the saved positions as an {@code INDEXED} selection. */
  private void writeIndexed(DataChunk chunk) {
    SelectionWriter writer = chunk.selectionWriter();
    MemorySegment out = writer.beginIndexed(domain, selected);
    for (int i = 0; i < selected; i++) {
      out.set(NativeLayouts.LE_INT, (long) i << 2, positions[i]);
    }
    writer.publishIndexed(selected);
  }
}
