package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionWriter;
import java.lang.foreign.MemorySegment;

/**
 * In-place selection edits of the streaming operators, through the chunk's reusable selection
 * writer: no vector data is copied or compacted, and every edit keeps the selection's form where
 * the form can express the result ({@code ALL} prefixes stay {@code ALL}, bitmasks stay bitmasks).
 * Per-batch work is a primitive loop over selected positions; nothing is allocated.
 */
final class SelectionEdits {

  private SelectionEdits() {}

  /** The selected positions' count over the chunks at {@code scope}, times the multiplicity. */
  static long tupleCount(DataChunk[] chunks, int[] scope, long multiplicity) {
    long product = multiplicity;
    for (int position : scope) {
      product =
          MemorySizes.checkedMultiply(
              product, chunks[position].state().selection().selectedCount());
    }
    return product;
  }

  /** Keeps only the first {@code keep} selected positions of {@code chunk}. */
  static void keepPrefix(DataChunk chunk, int keep) {
    SelectionVector selection = chunk.state().selection();
    int domain = selection.domainCount();
    switch (selection.form()) {
      case ALL -> {
        int start = selection.start();
        if (start == 0) {
          chunk.selectAll(keep);
          return;
        }
        SelectionWriter writer = chunk.selectionWriter();
        MemorySegment out = writer.beginIndexed(domain, keep);
        for (int i = 0; i < keep; i++) {
          out.set(NativeLayouts.LE_INT, (long) i << 2, start + i);
        }
        writer.publishIndexed(keep);
      }
      case INDEXED -> {
        MemorySegment in = selection.positionsSegment();
        SelectionWriter writer = chunk.selectionWriter();
        MemorySegment out = writer.beginIndexed(domain, keep);
        for (int i = 0; i < keep; i++) {
          out.set(NativeLayouts.LE_INT, (long) i << 2, in.get(NativeLayouts.LE_INT, (long) i << 2));
        }
        writer.publishIndexed(keep);
      }
      case BITMASK -> {
        MemorySegment in = selection.bitmaskWords();
        SelectionWriter writer = chunk.selectionWriter();
        MemorySegment out = writer.beginBitmask(domain);
        int words = (domain + 63) >>> 6;
        int remaining = keep;
        for (int w = 0; w < words && remaining > 0; w++) {
          long word = in.get(NativeLayouts.LE_LONG, (long) w << 3);
          int bits = Long.bitCount(word);
          while (bits > remaining) {
            word &= ~Long.highestOneBit(word);
            bits--;
          }
          out.set(NativeLayouts.LE_LONG, (long) w << 3, word);
          remaining -= bits;
        }
        writer.publishBitmask();
      }
    }
  }

  /** Drops the first {@code skip} selected positions of {@code chunk}. */
  static void dropPrefix(DataChunk chunk, int skip) {
    SelectionVector selection = chunk.state().selection();
    int domain = selection.domainCount();
    int selected = (int) selection.selectedCount();
    int keep = selected - skip;
    switch (selection.form()) {
      case ALL -> {
        int start = selection.start();
        SelectionWriter writer = chunk.selectionWriter();
        MemorySegment out = writer.beginIndexed(domain, keep);
        for (int i = 0; i < keep; i++) {
          out.set(NativeLayouts.LE_INT, (long) i << 2, start + skip + i);
        }
        writer.publishIndexed(keep);
      }
      case INDEXED -> {
        MemorySegment in = selection.positionsSegment();
        SelectionWriter writer = chunk.selectionWriter();
        MemorySegment out = writer.beginIndexed(domain, keep);
        for (int i = 0; i < keep; i++) {
          out.set(
              NativeLayouts.LE_INT,
              (long) i << 2,
              in.get(NativeLayouts.LE_INT, (long) (i + skip) << 2));
        }
        writer.publishIndexed(keep);
      }
      case BITMASK -> {
        MemorySegment in = selection.bitmaskWords();
        SelectionWriter writer = chunk.selectionWriter();
        MemorySegment out = writer.beginBitmask(domain);
        int words = (domain + 63) >>> 6;
        int toDrop = skip;
        for (int w = 0; w < words; w++) {
          long word = in.get(NativeLayouts.LE_LONG, (long) w << 3);
          while (toDrop > 0 && word != 0) {
            word &= word - 1;
            toDrop--;
          }
          out.set(NativeLayouts.LE_LONG, (long) w << 3, word);
        }
        writer.publishBitmask();
      }
    }
  }
}
