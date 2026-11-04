package io.github.semyonsinchenko.ladybug4j.function.row;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.kernel.HashDefinitions;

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
}
