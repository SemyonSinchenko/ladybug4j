package io.github.semyonsinchenko.ladybug4j.function.row;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.kernel.HashDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.IntervalDefinitions;
import java.lang.foreign.MemorySegment;

/**
 * The one scalar "hash the key value at a position" dispatch. A null hashes to native's {@code
 * NULL_HASH}; every other value goes to its {@link HashDefinitions} overload. It replaces the
 * per-operator copies of this switch, is called per flat key per batch, and is never called per row
 * of a batch loop.
 *
 * <p>Lifetime: stateless utility.
 */
public final class KeyHashing {

  private KeyHashing() {}

  /** The native hash of {@code view}'s value at {@code position}. */
  public static long hashAt(KeyType type, VectorView view, int position) {
    if (view.mayHaveNulls() && !view.isValid(position)) {
      return NativeFormat.HASH_NULL;
    }
    return switch (type) {
      case BOOL -> HashDefinitions.hashBool(view.getBoolean(position));
      case INT8 -> HashDefinitions.hashInteger(view.getByte(position));
      case INT16 -> HashDefinitions.hashInteger(view.getShort(position));
      case INT32 -> HashDefinitions.hashInteger(view.getInt(position));
      case INT64 -> HashDefinitions.hashInteger(view.getLong(position));
      case UINT8 -> HashDefinitions.hashInteger(Byte.toUnsignedLong(view.getByte(position)));
      case UINT16 -> HashDefinitions.hashInteger(Short.toUnsignedLong(view.getShort(position)));
      case UINT32 -> HashDefinitions.hashInteger(Integer.toUnsignedLong(view.getInt(position)));
      case UINT64 -> HashDefinitions.hashInteger(view.getLong(position));
      case INT128, UINT128 ->
          HashDefinitions.hashInt128(view.int128Low(position), view.int128High(position));
      case INTERVAL ->
          IntervalDefinitions.hashInterval(view.int128Low(position), view.int128High(position));
      case FLOAT -> HashDefinitions.hashFloat(view.getFloat(position));
      case DOUBLE -> HashDefinitions.hashDouble(view.getDouble(position));
      case STRING -> {
        long start = view.utf8Start(position);
        yield HashDefinitions.hashString(
            view.data(), start, (int) (view.utf8End(position) - start));
      }
      case INTERNAL_ID ->
          HashDefinitions.hashInternalId(view.tableIdAt(position), view.offsetAt(position));
    };
  }

  /**
   * The native hashes of {@code view}'s values at {@code positions[0..count)} into {@code
   * out[0..count)}: one switch over the key type, then one counted loop. Nested traversal hashes
   * its scalar leaves through this method.
   */
  public static void hashInto(
      KeyType type, VectorView view, int[] positions, int count, long[] out) {
    boolean nulls = view.mayHaveNulls();
    switch (type) {
      case BOOL -> {
        for (int i = 0; i < count; i++) {
          int p = positions[i];
          out[i] =
              nulls && !view.isValid(p)
                  ? NativeFormat.HASH_NULL
                  : HashDefinitions.hashBool(view.getBoolean(p));
        }
      }
      case INT8, UINT8 -> {
        boolean unsigned = type == KeyType.UINT8;
        for (int i = 0; i < count; i++) {
          int p = positions[i];
          byte value = view.getByte(p);
          out[i] =
              nulls && !view.isValid(p)
                  ? NativeFormat.HASH_NULL
                  : HashDefinitions.hashInteger(unsigned ? Byte.toUnsignedLong(value) : value);
        }
      }
      case INT16, UINT16 -> {
        boolean unsigned = type == KeyType.UINT16;
        for (int i = 0; i < count; i++) {
          int p = positions[i];
          short value = view.getShort(p);
          out[i] =
              nulls && !view.isValid(p)
                  ? NativeFormat.HASH_NULL
                  : HashDefinitions.hashInteger(unsigned ? Short.toUnsignedLong(value) : value);
        }
      }
      case INT32, UINT32 -> {
        boolean unsigned = type == KeyType.UINT32;
        for (int i = 0; i < count; i++) {
          int p = positions[i];
          int value = view.getInt(p);
          out[i] =
              nulls && !view.isValid(p)
                  ? NativeFormat.HASH_NULL
                  : HashDefinitions.hashInteger(unsigned ? Integer.toUnsignedLong(value) : value);
        }
      }
      case INT64, UINT64 -> {
        for (int i = 0; i < count; i++) {
          int p = positions[i];
          out[i] =
              nulls && !view.isValid(p)
                  ? NativeFormat.HASH_NULL
                  : HashDefinitions.hashInteger(view.getLong(p));
        }
      }
      case INT128, UINT128 -> {
        for (int i = 0; i < count; i++) {
          int p = positions[i];
          out[i] =
              nulls && !view.isValid(p)
                  ? NativeFormat.HASH_NULL
                  : HashDefinitions.hashInt128(view.int128Low(p), view.int128High(p));
        }
      }
      case INTERVAL -> {
        for (int i = 0; i < count; i++) {
          int p = positions[i];
          out[i] =
              nulls && !view.isValid(p)
                  ? NativeFormat.HASH_NULL
                  : IntervalDefinitions.hashInterval(view.int128Low(p), view.int128High(p));
        }
      }
      case FLOAT -> {
        for (int i = 0; i < count; i++) {
          int p = positions[i];
          out[i] =
              nulls && !view.isValid(p)
                  ? NativeFormat.HASH_NULL
                  : HashDefinitions.hashFloat(view.getFloat(p));
        }
      }
      case DOUBLE -> {
        for (int i = 0; i < count; i++) {
          int p = positions[i];
          out[i] =
              nulls && !view.isValid(p)
                  ? NativeFormat.HASH_NULL
                  : HashDefinitions.hashDouble(view.getDouble(p));
        }
      }
      case STRING -> {
        MemorySegment data = view.data();
        for (int i = 0; i < count; i++) {
          int p = positions[i];
          if (nulls && !view.isValid(p)) {
            out[i] = NativeFormat.HASH_NULL;
          } else {
            long start = view.utf8Start(p);
            out[i] = HashDefinitions.hashString(data, start, (int) (view.utf8End(p) - start));
          }
        }
      }
      case INTERNAL_ID -> {
        for (int i = 0; i < count; i++) {
          int p = positions[i];
          out[i] =
              nulls && !view.isValid(p)
                  ? NativeFormat.HASH_NULL
                  : HashDefinitions.hashInternalId(view.tableIdAt(p), view.offsetAt(p));
        }
      }
    }
  }
}
