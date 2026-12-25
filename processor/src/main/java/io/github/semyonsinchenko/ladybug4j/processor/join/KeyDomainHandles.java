package io.github.semyonsinchenko.ladybug4j.processor.join;

import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyType;
import java.util.Arrays;

/**
 * One worker's group handles of a single aggregate key with a small domain: the handle of each
 * value's entry, and of the null key's, as {@link HashTable.WorkerPartitions#findOrAppend} returned
 * it. A batch whose every key already has a handle skips hashing and the directory probe; any other
 * batch takes the hash path and records its handles. Handles are valid until the worker's directory
 * resets (a reset closes the partitions' runs), so all of them are dropped when the reset count
 * changes.
 *
 * <p>The domain is the whole type for {@code BOOL}, {@code INT8} and {@code UINT8}. For the wider
 * integer types it is a window of {@link #WINDOW} values, placed at the smallest key of the first
 * recorded batch and moved, with its recorded handles, when a later recorded key lies outside it
 * while every recorded key still fits one window. The worker gives the domain up for good when the
 * recorded keys span more than a window, so a key of a wide range pays a bounds pass over a few
 * batches per worker and then hashes as before.
 *
 * <p>Lifetime: worker-local scratch ({@code WORKER_LOCAL}); {@code 1 + 256} or {@code 1 + WINDOW}
 * longs, allocated once per worker, and a second buffer of a windowed key at its first move.
 */
public final class KeyDomainHandles {

  /** The values of a wider integer key's window. */
  static final int WINDOW = 1024;

  /** The null key's index; value {@code v} has index {@code 1 + v - base}, read unsigned. */
  private static final int NULL_INDEX = 0;

  private static final int BOOLEANS = 0;
  private static final int BYTES = 1;
  private static final int SHORTS = 2;
  private static final int INTS = 4;
  private static final int LONGS = 8;

  // BOOLEANS, BYTES (the whole type) or the byte width of a windowed integer key.
  private final int width;
  // The bits of the read value that hold the key: the type's width for unsigned keys, all for
  // signed ones, so a value is its key's numeric value in 64-bit two's complement.
  private final long mask;
  private long[] handles;
  // The handles' other buffer for a window move, allocated at the first move.
  private long[] spare;
  // The directory reset count the handles belong to; -1 before the first recorded batch.
  private long resets = -1;
  // The smallest value of a windowed key's window, set by the first recorded batch.
  private long base;
  private boolean based;
  // Set when a recorded batch held a key outside the window: the worker hashes from then on.
  private boolean abandoned;

  private KeyDomainHandles(int width, long mask, int values) {
    this.width = width;
    this.mask = mask;
    this.handles = new long[1 + values];
    Arrays.fill(handles, -1L);
  }

  /** The handles of a key of type {@code type}, or {@code null} when its domain is not small. */
  public static KeyDomainHandles of(KeyType type) {
    if (type == null) {
      return null;
    }
    return switch (type) {
      case BOOL -> new KeyDomainHandles(BOOLEANS, -1L, 2);
      case INT8, UINT8 -> new KeyDomainHandles(BYTES, -1L, 256);
      case INT16 -> new KeyDomainHandles(SHORTS, -1L, WINDOW);
      case UINT16 -> new KeyDomainHandles(SHORTS, 0xFFFFL, WINDOW);
      case INT32 -> new KeyDomainHandles(INTS, -1L, WINDOW);
      case UINT32 -> new KeyDomainHandles(INTS, 0xFFFF_FFFFL, WINDOW);
      case INT64, UINT64 -> new KeyDomainHandles(LONGS, -1L, WINDOW);
      case INT128, UINT128, INTERVAL, FLOAT, DOUBLE, STRING, INTERNAL_ID -> null;
    };
  }

  /**
   * Writes the handle of each of the {@code count} tuples' key ({@code key} at {@code flat}, or at
   * {@code tuples[t]} when {@code flat < 0}) to {@code out[t]}; false, with {@code out} partly
   * written, when the directory reset since the handles were recorded, the domain was given up, or
   * a key has no handle yet.
   */
  public boolean lookUp(
      long directoryResets, VectorView key, int flat, int[] tuples, int count, long[] out) {
    if (directoryResets != resets || abandoned) {
      return false;
    }
    if (flat >= 0) {
      int index = index(key, flat);
      long handle = index < 0 ? -1L : handles[index];
      if (handle < 0) {
        return false;
      }
      Arrays.fill(out, 0, count, handle);
      return true;
    }
    if (key.mayHaveNulls()) {
      return lookUpNullable(key, tuples, count, out);
    }
    if (width == BOOLEANS) {
      return lookUpBooleans(key, tuples, count, out);
    }
    if (width == BYTES) {
      return lookUpBytes(key, tuples, count, out);
    }
    if (width == SHORTS) {
      return lookUpShorts(key, tuples, count, out);
    }
    return width == INTS
        ? lookUpInts(key, tuples, count, out)
        : lookUpLongs(key, tuples, count, out);
  }

  private boolean lookUpBytes(VectorView key, int[] tuples, int count, long[] out) {
    final long[] known = handles;
    long missing = 0;
    for (int t = 0; t < count; t++) {
      long handle = known[1 + (key.getByte(tuples[t]) & 0xFF)];
      out[t] = handle;
      missing |= handle;
    }
    return missing >= 0;
  }

  private boolean lookUpBooleans(VectorView key, int[] tuples, int count, long[] out) {
    final long[] known = handles;
    long missing = 0;
    for (int t = 0; t < count; t++) {
      long handle = known[key.getBoolean(tuples[t]) ? 2 : 1];
      out[t] = handle;
      missing |= handle;
    }
    return missing >= 0;
  }

  // The windowed loops stop at the first key outside the window; a key inside it reads its handle,
  // and the batch is served only when no handle was missing.

  private boolean lookUpShorts(VectorView key, int[] tuples, int count, long[] out) {
    final long[] known = handles;
    final long low = base;
    final long bits = mask;
    long missing = 0;
    for (int t = 0; t < count; t++) {
      long offset = ((long) key.getShort(tuples[t]) & bits) - low;
      if (Long.compareUnsigned(offset, WINDOW) >= 0) {
        return false;
      }
      long handle = known[1 + (int) offset];
      out[t] = handle;
      missing |= handle;
    }
    return missing >= 0;
  }

  private boolean lookUpInts(VectorView key, int[] tuples, int count, long[] out) {
    final long[] known = handles;
    final long low = base;
    final long bits = mask;
    long missing = 0;
    for (int t = 0; t < count; t++) {
      long offset = ((long) key.getInt(tuples[t]) & bits) - low;
      if (Long.compareUnsigned(offset, WINDOW) >= 0) {
        return false;
      }
      long handle = known[1 + (int) offset];
      out[t] = handle;
      missing |= handle;
    }
    return missing >= 0;
  }

  private boolean lookUpLongs(VectorView key, int[] tuples, int count, long[] out) {
    final long[] known = handles;
    final long low = base;
    long missing = 0;
    for (int t = 0; t < count; t++) {
      long offset = key.getLong(tuples[t]) - low;
      if (Long.compareUnsigned(offset, WINDOW) >= 0) {
        return false;
      }
      long handle = known[1 + (int) offset];
      out[t] = handle;
      missing |= handle;
    }
    return missing >= 0;
  }

  private boolean lookUpNullable(VectorView key, int[] tuples, int count, long[] out) {
    final long[] known = handles;
    long missing = 0;
    for (int t = 0; t < count; t++) {
      int index = index(key, tuples[t]);
      if (index < 0) {
        return false;
      }
      long handle = known[index];
      out[t] = handle;
      missing |= handle;
    }
    return missing >= 0;
  }

  /**
   * Records the handles {@code found} of the {@code count} tuples of a hash-path batch. The batch's
   * handles are recorded only when the directory did not reset during it ({@code before} equals
   * {@code after}), since earlier tuples' handles may then predate the reset. The first recorded
   * batch of a windowed key places the window at its smallest key; a recorded key outside the
   * window gives the domain up.
   */
  public void record(
      long before, long after, VectorView key, int flat, int[] tuples, int count, long[] found) {
    if (abandoned) {
      return;
    }
    if (after != resets) {
      Arrays.fill(handles, -1L);
      resets = after;
    }
    if (before != after) {
      return;
    }
    if (width > BYTES && !based) {
      placeWindow(key, flat, tuples, count);
    }
    for (int t = 0; t < count; t++) {
      int row = flat >= 0 ? flat : tuples[t];
      int index = index(key, row);
      if (index < 0) {
        if (!move(value(key, row))) {
          abandoned = true;
          return;
        }
        index = index(key, row);
      }
      handles[index] = found[t];
    }
  }

  private void placeWindow(VectorView key, int flat, int[] tuples, int count) {
    long smallest = 0;
    boolean any = false;
    for (int t = 0; t < count; t++) {
      int row = flat >= 0 ? flat : tuples[t];
      if (key.isValid(row)) {
        long value = value(key, row);
        smallest = any ? Math.min(smallest, value) : value;
        any = true;
      }
    }
    if (any) {
      base = smallest;
      based = true;
    }
  }

  /**
   * Moves the window, with its handles, so it holds {@code value} and every recorded key; false
   * when they span a window or more. Runs only for a recorded key outside the window; the first
   * move allocates the spare buffer the two swap between.
   */
  private boolean move(long value) {
    int first = 1;
    while (first <= WINDOW && handles[first] < 0) {
      first++;
    }
    int last = WINDOW;
    while (last >= first && handles[last] < 0) {
      last--;
    }
    long newLow = first > last ? value : Math.min(base + first - 1, value);
    long newHigh = first > last ? value : Math.max(base + last - 1, value);
    if (Long.compareUnsigned(newHigh - newLow, WINDOW) >= 0) {
      return false;
    }
    long newBase = value < base ? newLow : newHigh - WINDOW + 1;
    int shift = (int) (newBase - base);
    long[] moved = spare == null ? new long[1 + WINDOW] : spare;
    Arrays.fill(moved, -1L);
    moved[NULL_INDEX] = handles[NULL_INDEX];
    for (int index = first; index <= last; index++) {
      moved[index - shift] = handles[index];
    }
    spare = handles;
    handles = moved;
    base = newBase;
    return true;
  }

  /** The key's numeric value at {@code row} of a windowed key. */
  private long value(VectorView key, int row) {
    if (width == SHORTS) {
      return (long) key.getShort(row) & mask;
    }
    return width == INTS ? (long) key.getInt(row) & mask : key.getLong(row);
  }

  /** The handle index of the key at {@code row}, or -1 when it lies outside the window. */
  private int index(VectorView key, int row) {
    if (!key.isValid(row)) {
      return NULL_INDEX;
    }
    if (width == BOOLEANS) {
      return key.getBoolean(row) ? 2 : 1;
    }
    if (width == BYTES) {
      return 1 + (key.getByte(row) & 0xFF);
    }
    long offset = value(key, row) - base;
    return based && Long.compareUnsigned(offset, WINDOW) < 0 ? 1 + (int) offset : -1;
  }
}
