package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyType;
import java.util.Arrays;

/**
 * One worker's group handles of a single aggregate key whose type bounds it to at most 256 values
 * ({@code BOOL}, {@code INT8}, {@code UINT8}): the handle of each value's entry, and of the null
 * key's, as {@link HashTable.WorkerPartitions#findOrAppend} returned it. A batch whose every key
 * already has a handle skips hashing and the directory probe; any other batch takes the hash path
 * and records its handles. Handles are valid until the worker's directory resets (a reset closes
 * the partitions' runs), so all of them are dropped when the reset count changes.
 *
 * <p>Lifetime: worker-local scratch ({@code WORKER_LOCAL}); 257 longs, allocated once per worker.
 */
final class KeyDomainHandles {

  /** The null key's index; value {@code v} has index {@code 1 + v}, read unsigned. */
  private static final int NULL_INDEX = 0;

  private final boolean booleans;
  private final long[] handles = new long[257];
  // The directory reset count the handles belong to; -1 before the first recorded batch.
  private long resets = -1;

  private KeyDomainHandles(boolean booleans) {
    this.booleans = booleans;
  }

  /** The handles of a key of type {@code type}, or {@code null} when its domain is not small. */
  static KeyDomainHandles of(KeyType type) {
    if (type == null) {
      return null;
    }
    return switch (type) {
      case BOOL -> new KeyDomainHandles(true);
      case INT8, UINT8 -> new KeyDomainHandles(false);
      case INT16,
          INT32,
          INT64,
          UINT16,
          UINT32,
          UINT64,
          INT128,
          UINT128,
          INTERVAL,
          FLOAT,
          DOUBLE,
          STRING,
          INTERNAL_ID ->
          null;
    };
  }

  /**
   * Writes the handle of each of the {@code count} tuples' key ({@code key} at {@code flat}, or at
   * {@code tuples[t]} when {@code flat < 0}) to {@code out[t]}; false, with {@code out} partly
   * written, when the directory reset since the handles were recorded or a key has none yet.
   */
  boolean lookUp(
      long directoryResets, VectorView key, int flat, int[] tuples, int count, long[] out) {
    if (directoryResets != resets) {
      return false;
    }
    if (flat >= 0) {
      long handle = handles[index(key, flat)];
      if (handle < 0) {
        return false;
      }
      Arrays.fill(out, 0, count, handle);
      return true;
    }
    if (key.mayHaveNulls()) {
      return lookUpNullable(key, tuples, count, out);
    }
    return booleans
        ? lookUpBooleans(key, tuples, count, out)
        : lookUpBytes(key, tuples, count, out);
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

  private boolean lookUpNullable(VectorView key, int[] tuples, int count, long[] out) {
    final long[] known = handles;
    long missing = 0;
    for (int t = 0; t < count; t++) {
      long handle = known[index(key, tuples[t])];
      out[t] = handle;
      missing |= handle;
    }
    return missing >= 0;
  }

  /**
   * Records the handles {@code found} of the {@code count} tuples of a hash-path batch. The batch's
   * handles are recorded only when the directory did not reset during it ({@code before} equals
   * {@code after}), since earlier tuples' handles may then predate the reset.
   */
  void record(
      long before, long after, VectorView key, int flat, int[] tuples, int count, long[] found) {
    if (after != resets) {
      Arrays.fill(handles, -1L);
      resets = after;
    }
    if (before != after) {
      return;
    }
    for (int t = 0; t < count; t++) {
      handles[index(key, flat >= 0 ? flat : tuples[t])] = found[t];
    }
  }

  private int index(VectorView key, int row) {
    if (!key.isValid(row)) {
      return NULL_INDEX;
    }
    return booleans ? (key.getBoolean(row) ? 2 : 1) : 1 + (key.getByte(row) & 0xFF);
  }
}
