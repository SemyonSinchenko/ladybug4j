package io.github.semyonsinchenko.ladybug4j.function.aggregate;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.kernel.HashDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ListWriter;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyType;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;

/**
 * The {@code COLLECT} state of one aggregate entry: a singly linked list of element nodes in the
 * entry's {@link ByteStore}, native's {@code CollectState} with store locations for pointers.
 *
 * <p>State columns: column 0 holds two {@code int64} words per entry, the location plus one of the
 * first node ({@code head}) and of the last node ({@code tail}), 0 while the list is empty; column
 * 1 holds the {@code int64} element count. A location is the store's {@code (buffer << 32) |
 * offset}; a store's buffers never move, and a spilled store is restored with the same buffer
 * indexes and offsets, so locations stay valid for the store's lifetime.
 *
 * <p>Node layout, little-endian and unaligned: the next node's location plus one (0 for the last
 * node), then the element. A fixed-width element is its value's bytes in the argument's layout, a
 * {@code BOOL} one byte 0 or 1 ({@link #elementWidth}); a {@code STRING} node holds the location of
 * its bytes and their length ({@value #STRING_NODE} bytes in all), and the bytes are appended right
 * after it. A node is reserved whole, so it never spans two buffers.
 *
 * <p>Elements keep arrival order: a value of multiplicity {@code m} is appended {@code m} times, a
 * combine appends copies of the source list's elements after the target's, and nulls are skipped.
 * Each entry point dispatches on the element form once and runs one loop. Stateless and
 * thread-safe; every method works on the caller's entries.
 */
final class CollectLists {

  /** The bytes of a {@code STRING} node: next, bytes location, length. */
  static final int STRING_NODE = 20;

  /** The element width of a nested element's node: its {@code int64} store row. */
  static final int NESTED_WIDTH = Long.BYTES;

  private CollectLists() {}

  /**
   * The stored width of one element of {@code type}: 1, 2, 4, 8 or 16 bytes, a {@code BOOL} as one
   * byte, or 0 for a {@code STRING}, stored out of its node.
   */
  static int elementWidth(KeyType type) {
    return switch (type) {
      case BOOL, INT8, UINT8 -> 1;
      case INT16, UINT16 -> Short.BYTES;
      case INT32, UINT32, FLOAT -> Integer.BYTES;
      case INT64, UINT64, DOUBLE -> Long.BYTES;
      case INT128, UINT128, INTERVAL -> 16;
      case STRING -> 0;
      case INTERNAL_ID -> throw new IllegalArgumentException("COLLECT over INTERNAL_ID");
    };
  }

  /**
   * Appends argument row {@code positions[i]} of {@code argument} to entry {@code i}, {@code
   * multiplicity} times, for every {@code i < count} whose row is valid.
   */
  static void appendEach(
      AggregateEntries entries,
      int count,
      VectorView argument,
      int[] positions,
      long multiplicity,
      KeyType type,
      int width,
      int head,
      int size) {
    if (type == KeyType.STRING) {
      MemorySegment data = argument.data();
      MemorySegment offsets = argument.offsets();
      long base = argument.base();
      for (int i = 0; i < count; i++) {
        int position = positions[i];
        if (argument.isValid(position)) {
          long row = base + position;
          long start = offsets.get(NativeLayouts.LE_INT, row << 2) & 0xFFFFFFFFL;
          long end = offsets.get(NativeLayouts.LE_INT, (row + 1) << 2) & 0xFFFFFFFFL;
          for (long m = 0; m < multiplicity; m++) {
            appendString(entries, i, data, start, (int) (end - start), head, size);
          }
        }
      }
    } else if (type == KeyType.BOOL) {
      for (int i = 0; i < count; i++) {
        int position = positions[i];
        if (argument.isValid(position)) {
          long value = argument.getBoolean(position) ? 1 : 0;
          for (long m = 0; m < multiplicity; m++) {
            appendFixed(entries, i, value, 0, 1, head, size);
          }
        }
      }
    } else {
      MemorySegment data = argument.data();
      long base = argument.base();
      for (int i = 0; i < count; i++) {
        int position = positions[i];
        if (argument.isValid(position)) {
          long at = (base + position) * width;
          for (long m = 0; m < multiplicity; m++) {
            appendBytes(entries, i, data, at, width, head, size);
          }
        }
      }
    }
  }

  /**
   * Appends the valid rows {@code positions[0..count)} of {@code argument} to entry {@code index},
   * each {@code multiplicity} times.
   */
  static void appendAll(
      AggregateEntries entries,
      int index,
      VectorView argument,
      int[] positions,
      int count,
      long multiplicity,
      KeyType type,
      int width,
      int head,
      int size) {
    if (type == KeyType.STRING) {
      MemorySegment data = argument.data();
      MemorySegment offsets = argument.offsets();
      long base = argument.base();
      for (int i = 0; i < count; i++) {
        int position = positions[i];
        if (argument.isValid(position)) {
          long row = base + position;
          long start = offsets.get(NativeLayouts.LE_INT, row << 2) & 0xFFFFFFFFL;
          long end = offsets.get(NativeLayouts.LE_INT, (row + 1) << 2) & 0xFFFFFFFFL;
          for (long m = 0; m < multiplicity; m++) {
            appendString(entries, index, data, start, (int) (end - start), head, size);
          }
        }
      }
    } else if (type == KeyType.BOOL) {
      for (int i = 0; i < count; i++) {
        int position = positions[i];
        if (argument.isValid(position)) {
          long value = argument.getBoolean(position) ? 1 : 0;
          for (long m = 0; m < multiplicity; m++) {
            appendFixed(entries, index, value, 0, 1, head, size);
          }
        }
      }
    } else {
      MemorySegment data = argument.data();
      long base = argument.base();
      for (int i = 0; i < count; i++) {
        int position = positions[i];
        if (argument.isValid(position)) {
          long at = (base + position) * width;
          for (long m = 0; m < multiplicity; m++) {
            appendBytes(entries, index, data, at, width, head, size);
          }
        }
      }
    }
  }

  /**
   * Appends one fixed-width element of {@code width} bytes, {@code low} holding a value of up to 8
   * bytes in its low bits and {@code high} the upper word of a 16-byte value.
   */
  static void appendFixed(
      AggregateEntries entries, int index, long low, long high, int width, int head, int size) {
    ByteStore store = entries.store(index);
    long location = store.allocate(Long.BYTES + width);
    MemorySegment buffer = store.buffer((int) (location >>> 32));
    long node = location & 0xFFFFFFFFL;
    buffer.set(NativeLayouts.LE_LONG, node, 0L);
    long at = node + Long.BYTES;
    switch (width) {
      case 1 -> buffer.set(ValueLayout.JAVA_BYTE, at, (byte) low);
      case Short.BYTES -> buffer.set(NativeLayouts.LE_SHORT, at, (short) low);
      case Integer.BYTES -> buffer.set(NativeLayouts.LE_INT, at, (int) low);
      case Long.BYTES -> buffer.set(NativeLayouts.LE_LONG, at, low);
      default -> {
        buffer.set(NativeLayouts.LE_LONG, at, low);
        buffer.set(NativeLayouts.LE_LONG, at + 8, high);
      }
    }
    link(entries, index, location, head, size);
  }

  /**
   * Appends one fixed-width element whose {@code width} bytes start at {@code at} of {@code data}.
   */
  private static void appendBytes(
      AggregateEntries entries,
      int index,
      MemorySegment data,
      long at,
      int width,
      int head,
      int size) {
    ByteStore store = entries.store(index);
    long location = store.allocate(Long.BYTES + width);
    MemorySegment buffer = store.buffer((int) (location >>> 32));
    long node = location & 0xFFFFFFFFL;
    buffer.set(NativeLayouts.LE_LONG, node, 0L);
    MemorySegment.copy(data, at, buffer, node + Long.BYTES, width);
    link(entries, index, location, head, size);
  }

  /**
   * Appends one {@code STRING} element of {@code length} bytes of {@code data} at {@code start}.
   */
  static void appendString(
      AggregateEntries entries,
      int index,
      MemorySegment data,
      long start,
      int length,
      int head,
      int size) {
    ByteStore store = entries.store(index);
    long location = store.allocate(STRING_NODE);
    long bytes = length == 0 ? 0 : store.append(data, start, length);
    MemorySegment buffer = store.buffer((int) (location >>> 32));
    long node = location & 0xFFFFFFFFL;
    buffer.set(NativeLayouts.LE_LONG, node, 0L);
    buffer.set(NativeLayouts.LE_LONG, node + 8, bytes);
    buffer.set(NativeLayouts.LE_INT, node + 16, length);
    link(entries, index, location, head, size);
  }

  /** Links the node at {@code location} after the entry's tail and counts it. */
  private static void link(AggregateEntries entries, int index, long location, int head, int size) {
    MemorySegment region = entries.region(index);
    long words = entries.column(index, head) + (entries.rows[index] << 4);
    long tail = region.get(NativeLayouts.LE_LONG, words + 8);
    if (tail == 0) {
      region.set(NativeLayouts.LE_LONG, words, location + 1);
    } else {
      long previous = tail - 1;
      entries
          .store(index)
          .buffer((int) (previous >>> 32))
          .set(NativeLayouts.LE_LONG, previous & 0xFFFFFFFFL, location + 1);
    }
    region.set(NativeLayouts.LE_LONG, words + 8, location + 1);
    long countAt = entries.column(index, size) + (entries.rows[index] << 3);
    region.set(NativeLayouts.LE_LONG, countAt, region.get(NativeLayouts.LE_LONG, countAt) + 1);
  }

  /** The location plus one of entry {@code index}'s first node, or 0 for an empty list. */
  private static long first(AggregateEntries entries, int index, int head, int size) {
    MemorySegment region = entries.region(index);
    long count =
        region.get(NativeLayouts.LE_LONG, entries.column(index, size) + (entries.rows[index] << 3));
    if (count == 0) {
      return 0;
    }
    return region.get(
        NativeLayouts.LE_LONG, entries.column(index, head) + (entries.rows[index] << 4));
  }

  /** Appends a copy of every element of {@code source}'s entry {@code from} to entry {@code to}. */
  static void combine(
      AggregateEntries target,
      int to,
      AggregateEntries source,
      int from,
      int width,
      int head,
      int size) {
    ByteStore store = source.store(from);
    long next = first(source, from, head, size);
    if (width == 0) {
      while (next != 0) {
        long location = next - 1;
        MemorySegment buffer = store.buffer((int) (location >>> 32));
        long node = location & 0xFFFFFFFFL;
        long bytes = buffer.get(NativeLayouts.LE_LONG, node + 8);
        int length = buffer.get(NativeLayouts.LE_INT, node + 16);
        appendString(
            target,
            to,
            store.buffer((int) (bytes >>> 32)),
            bytes & 0xFFFFFFFFL,
            length,
            head,
            size);
        next = buffer.get(NativeLayouts.LE_LONG, node);
      }
      return;
    }
    while (next != 0) {
      long location = next - 1;
      MemorySegment buffer = store.buffer((int) (location >>> 32));
      long node = location & 0xFFFFFFFFL;
      appendBytes(target, to, buffer, node + Long.BYTES, width, head, size);
      next = buffer.get(NativeLayouts.LE_LONG, node);
    }
  }

  /**
   * Writes entry {@code index}'s list, in arrival order, as the valid list at {@code row} of the
   * writer's bound vector.
   */
  static void write(
      AggregateEntries entries,
      int index,
      ListWriter writer,
      int row,
      KeyType type,
      int head,
      int size) {
    writer.begin(row);
    ByteStore store = entries.store(index);
    long next = first(entries, index, head, size);
    if (type == KeyType.STRING) {
      while (next != 0) {
        long location = next - 1;
        MemorySegment buffer = store.buffer((int) (location >>> 32));
        long node = location & 0xFFFFFFFFL;
        long bytes = buffer.get(NativeLayouts.LE_LONG, node + 8);
        int length = buffer.get(NativeLayouts.LE_INT, node + 16);
        writer.appendText(store.buffer((int) (bytes >>> 32)), bytes & 0xFFFFFFFFL, length);
        next = buffer.get(NativeLayouts.LE_LONG, node);
      }
    } else if (type == KeyType.BOOL) {
      while (next != 0) {
        long location = next - 1;
        MemorySegment buffer = store.buffer((int) (location >>> 32));
        long node = location & 0xFFFFFFFFL;
        writer.appendBoolean(buffer.get(ValueLayout.JAVA_BYTE, node + Long.BYTES) != 0);
        next = buffer.get(NativeLayouts.LE_LONG, node);
      }
    } else {
      while (next != 0) {
        long location = next - 1;
        MemorySegment buffer = store.buffer((int) (location >>> 32));
        long node = location & 0xFFFFFFFFL;
        writer.appendFixed(buffer, node + Long.BYTES);
        next = buffer.get(NativeLayouts.LE_LONG, node);
      }
    }
    writer.end(row);
  }

  /**
   * Appends row {@code positions[i]} of {@code argument}, a nested value, to entry {@code i}'s
   * store of element group {@code group}, {@code multiplicity} times, for every {@code i < count}
   * whose row is valid.
   */
  static void appendNestedEach(
      AggregateEntries entries,
      int count,
      VectorView argument,
      int[] positions,
      long multiplicity,
      int group,
      int head,
      int size) {
    for (int i = 0; i < count; i++) {
      int position = positions[i];
      if (argument.isValid(position)) {
        appendNested(entries, i, argument, position, multiplicity, group, head, size);
      }
    }
  }

  /**
   * Appends the valid nested rows {@code positions[0..count)} of {@code argument} to entry {@code
   * index}, each {@code multiplicity} times.
   */
  static void appendNestedAll(
      AggregateEntries entries,
      int index,
      VectorView argument,
      int[] positions,
      int count,
      long multiplicity,
      int group,
      int head,
      int size) {
    for (int i = 0; i < count; i++) {
      int position = positions[i];
      if (argument.isValid(position)) {
        appendNested(entries, index, argument, position, multiplicity, group, head, size);
      }
    }
  }

  /** Appends the valid nested value at {@code position} {@code multiplicity} times. */
  static void appendNested(
      AggregateEntries entries,
      int index,
      VectorView argument,
      int position,
      long multiplicity,
      int group,
      int head,
      int size) {
    ElementStore store = entries.elements(index, group);
    for (long m = 0; m < multiplicity; m++) {
      long row = store.appendElement(argument, position);
      appendFixed(entries, index, row, 0, NESTED_WIDTH, head, size);
    }
  }

  /**
   * Appends a copy of every nested element of {@code source}'s entry {@code from} to entry {@code
   * to}, copying each element into the target's store.
   */
  static void combineNested(
      AggregateEntries target,
      int to,
      AggregateEntries source,
      int from,
      int group,
      int head,
      int size) {
    ByteStore nodes = source.store(from);
    ElementStore elements = source.elements(from, group);
    ElementStore into = target.elements(to, group);
    long next = first(source, from, head, size);
    while (next != 0) {
      long location = next - 1;
      MemorySegment buffer = nodes.buffer((int) (location >>> 32));
      long node = location & 0xFFFFFFFFL;
      long element = buffer.get(NativeLayouts.LE_LONG, node + Long.BYTES);
      // Two entries of one worker partition share its store (a key inserted again after the
      // partition's directory went stale): the element row is shared, never copied onto itself.
      long row = into == elements ? element : into.copyElement(elements, element);
      appendFixed(target, to, row, 0, NESTED_WIDTH, head, size);
      next = buffer.get(NativeLayouts.LE_LONG, node);
    }
  }

  /**
   * Writes entry {@code index}'s nested elements, in arrival order, as the valid list at {@code
   * row}. With {@code idField} at least 0 the elements are nodes or relationships whose internal ID
   * is that struct field, and an element whose ID an earlier element has is dropped.
   */
  static void writeNested(
      AggregateEntries entries,
      int index,
      ListWriter writer,
      int row,
      int group,
      int idField,
      int head,
      int size) {
    MemorySegment region = entries.region(index);
    long count =
        region.get(NativeLayouts.LE_LONG, entries.column(index, size) + (entries.rows[index] << 3));
    if (count > Integer.MAX_VALUE) {
      throw new IllegalStateException("a COLLECT list of " + count + " elements");
    }
    int[] positions = writer.positionScratch((int) count);
    ByteStore nodes = entries.store(index);
    long next = first(entries, index, head, size);
    int n = 0;
    while (next != 0) {
      long location = next - 1;
      MemorySegment buffer = nodes.buffer((int) (location >>> 32));
      long node = location & 0xFFFFFFFFL;
      positions[n++] = Math.toIntExact(buffer.get(NativeLayouts.LE_LONG, node + Long.BYTES));
      next = buffer.get(NativeLayouts.LE_LONG, node);
    }
    writer.begin(row);
    if (n == 0) {
      // An empty store has no element view.
      writer.end(row);
      return;
    }
    VectorView elements = entries.elements(index, group).elementView();
    if (idField >= 0) {
      n = firstOfEachId(elements.child(idField), positions, n, writer);
    }
    writer.appendPositions(elements, positions, n);
    writer.end(row);
  }

  /**
   * Keeps, in order, the first of {@code positions[0..count)} for each internal ID of {@code ids};
   * returns the kept count. An open-addressing set of {@code (table, offset)} pairs in the writer's
   * scratch, cleared per list.
   */
  private static int firstOfEachId(VectorView ids, int[] positions, int count, ListWriter writer) {
    int slots = Integer.highestOneBit(Math.max(1, count) * 2 - 1) << 1;
    long[] set = writer.longScratch(slots * 2);
    Arrays.fill(set, 0, slots * 2, -1L);
    int mask = slots - 1;
    int kept = 0;
    for (int i = 0; i < count; i++) {
      int position = positions[i];
      long table = ids.tableIdAt(position);
      long offset = ids.offsetAt(position);
      int slot = (int) (HashDefinitions.hashInternalId(table, offset) & mask);
      while (true) {
        long storedTable = set[slot * 2];
        if (storedTable == -1L) {
          set[slot * 2] = table;
          set[slot * 2 + 1] = offset;
          positions[kept++] = position;
          break;
        }
        if (storedTable == table && set[slot * 2 + 1] == offset) {
          break;
        }
        slot = (slot + 1) & mask;
      }
    }
    return kept;
  }
}
