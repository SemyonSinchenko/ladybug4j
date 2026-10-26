package io.github.semyonsinchenko.ladybug4j.function.hash;

import io.github.semyonsinchenko.ladybug4j.common.types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.Validity;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.string.StringKernels;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;

/**
 * Native {@code VectorHashFunction::computeHash} and {@code combineHash} of Ladybug {@code v0.21.1}
 * for the benchmark key types: {@code BOOL}, {@code INT64}, {@code DATE} (its physical {@code
 * INT32}), {@code STRING}, and {@code INTERNAL_ID}. Integers are sign-extended to 64 bits and mixed
 * with {@code murmurhash64}; an internal ID hashes as {@code mm(offset) ^ mm(tableId)}; a string
 * hashes as {@link StringKernels#hash}; a null key hashes to {@link StringKernels#NULL_HASH}.
 * Several keys combine left to right as {@code combine(previous, keyHash)}.
 *
 * <p>The key and the hash vector share one row domain: the hash of selected position {@code p} is
 * written at row {@code p} of the caller-owned non-nullable {@code fixedWidth(8)} hash view.
 * Unselected positions are neither read nor written. Each call dispatches once on the key type and
 * selection form and then runs a primitive loop; it allocates only the key's view shell.
 *
 * <p>Lifetime: stateless utility.
 */
public final class VectorHashFunctions {

  private static final ValueLayout.OfInt INT_LE =
      ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
  private static final ValueLayout.OfLong LONG_LE =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);

  private VectorHashFunctions() {}

  /**
   * Writes the native hash of every selected key into {@code hashOut} at the key's position.
   *
   * <p>{@code keyType} is the key's physical type; it selects the native hash overload, because a
   * layout alone does not distinguish, for example, {@code INT64} from {@code DOUBLE}.
   *
   * @throws IllegalArgumentException for a key type without a native hash kernel here, a key layout
   *     that does not match {@code keyType}, a hash view that is not non-nullable {@code
   *     fixedWidth(8)}, or a selection reaching past either vector's rows
   */
  public static void computeHash(
      PhysicalTypeId keyType, ValueVector key, SelectionVector selection, VectorView hashOut) {
    hash(keyType, key, selection, hashOut, false);
  }

  /**
   * Replaces each selected hash in {@code hashInOut} with {@code combine(previous, keyHash)}.
   *
   * @throws IllegalArgumentException as {@link #computeHash}
   */
  public static void combineHash(
      PhysicalTypeId keyType, ValueVector key, SelectionVector selection, VectorView hashInOut) {
    hash(keyType, key, selection, hashInOut, true);
  }

  private static void hash(
      PhysicalTypeId keyType,
      ValueVector key,
      SelectionVector selection,
      VectorView hashes,
      boolean combine) {
    requireKeyLayout(keyType, key.layout());
    VectorLayout hashLayout = hashes.layout();
    if (hashLayout.form() != VectorLayout.Form.FIXED_WIDTH
        || hashLayout.byteWidth() != 8
        || hashLayout.nullable()) {
      throw new IllegalArgumentException("hashes need a non-nullable fixedWidth(8) view");
    }
    VectorView keys = key.view();
    int last = selection.lastPosition();
    if (last >= keys.count() || last >= hashes.count()) {
      throw new IllegalArgumentException(
          "selection reaches row "
              + last
              + " past the key's "
              + keys.count()
              + " or the hash view's "
              + hashes.count()
              + " rows");
    }
    switch (keyType) {
      case BOOL -> hashBool(keys, selection, hashes, combine);
      case INT64 -> hashInt64(keys, selection, hashes, combine);
      case INT32 -> hashInt32(keys, selection, hashes, combine);
      case STRING -> hashString(keys, selection, hashes, combine);
      case INTERNAL_ID -> hashInternalId(keys, selection, hashes, combine);
      default -> throw new IllegalStateException("unreachable key type " + keyType);
    }
  }

  /**
   * Rejects a key type outside the supported overloads, and a layout that is not that type's
   * physical layout.
   */
  static void requireKeyLayout(PhysicalTypeId keyType, VectorLayout layout) {
    boolean matches =
        switch (keyType) {
          case BOOL -> layout.form() == VectorLayout.Form.BOOLEAN;
          case INT64 -> layout.form() == VectorLayout.Form.FIXED_WIDTH && layout.byteWidth() == 8;
          case INT32 -> layout.form() == VectorLayout.Form.FIXED_WIDTH && layout.byteWidth() == 4;
          case STRING -> layout.form() == VectorLayout.Form.UTF8;
          case INTERNAL_ID -> layout.form() == VectorLayout.Form.INTERNAL_ID;
          default -> throw new IllegalArgumentException("no native key kernel for type " + keyType);
        };
    if (!matches) {
      throw new IllegalArgumentException(
          "key layout " + layout + " is not the physical layout of " + keyType);
    }
  }

  /** Stores {@code keyHash}, or combines it into the stored hash, at row {@code row}. */
  private static void store(VectorView hashes, int row, long keyHash, boolean combine) {
    hashes.setLong(
        row, combine ? StringKernels.combineHashScalar(hashes.getLong(row), keyHash) : keyHash);
  }

  private static boolean isNull(boolean nullable, MemorySegment validity, int base, int row) {
    return nullable && !Validity.isValid(validity, (long) base + row);
  }

  private static void hashBool(
      VectorView keys, SelectionVector selection, VectorView hashes, boolean combine) {
    boolean nullable = keys.mayHaveNulls();
    MemorySegment validity = keys.validity();
    MemorySegment data = keys.data();
    int base = keys.base();
    switch (selection.form()) {
      case ALL -> {
        int end = selection.start() + selection.count();
        for (int row = selection.start(); row < end; row++) {
          store(hashes, row, boolHash(nullable, validity, data, base, row), combine);
        }
      }
      case INDEXED -> {
        MemorySegment positions = selection.positionsSegment();
        int count = (int) selection.selectedCount();
        for (int i = 0; i < count; i++) {
          int row = positions.get(INT_LE, (long) i << 2);
          store(hashes, row, boolHash(nullable, validity, data, base, row), combine);
        }
      }
      case BITMASK -> {
        MemorySegment words = selection.bitmaskWords();
        int wordCount = (int) ((selection.domainCount() + 63L) >>> 6);
        for (int w = 0; w < wordCount; w++) {
          long word = words.get(LONG_LE, (long) w << 3);
          while (word != 0) {
            int row = (w << 6) + Long.numberOfTrailingZeros(word);
            word &= word - 1;
            store(hashes, row, boolHash(nullable, validity, data, base, row), combine);
          }
        }
      }
    }
  }

  private static long boolHash(
      boolean nullable, MemorySegment validity, MemorySegment data, int base, int row) {
    if (isNull(nullable, validity, base, row)) {
      return StringKernels.NULL_HASH;
    }
    return StringKernels.murmurHash64(Validity.isValid(data, (long) base + row) ? 1 : 0);
  }

  private static void hashInt64(
      VectorView keys, SelectionVector selection, VectorView hashes, boolean combine) {
    boolean nullable = keys.mayHaveNulls();
    MemorySegment validity = keys.validity();
    MemorySegment data = keys.data();
    int base = keys.base();
    switch (selection.form()) {
      case ALL -> {
        int end = selection.start() + selection.count();
        for (int row = selection.start(); row < end; row++) {
          store(hashes, row, int64Hash(nullable, validity, data, base, row), combine);
        }
      }
      case INDEXED -> {
        MemorySegment positions = selection.positionsSegment();
        int count = (int) selection.selectedCount();
        for (int i = 0; i < count; i++) {
          int row = positions.get(INT_LE, (long) i << 2);
          store(hashes, row, int64Hash(nullable, validity, data, base, row), combine);
        }
      }
      case BITMASK -> {
        MemorySegment words = selection.bitmaskWords();
        int wordCount = (int) ((selection.domainCount() + 63L) >>> 6);
        for (int w = 0; w < wordCount; w++) {
          long word = words.get(LONG_LE, (long) w << 3);
          while (word != 0) {
            int row = (w << 6) + Long.numberOfTrailingZeros(word);
            word &= word - 1;
            store(hashes, row, int64Hash(nullable, validity, data, base, row), combine);
          }
        }
      }
    }
  }

  private static long int64Hash(
      boolean nullable, MemorySegment validity, MemorySegment data, int base, int row) {
    if (isNull(nullable, validity, base, row)) {
      return StringKernels.NULL_HASH;
    }
    return StringKernels.murmurHash64(data.get(LONG_LE, ((long) base + row) << 3));
  }

  private static void hashInt32(
      VectorView keys, SelectionVector selection, VectorView hashes, boolean combine) {
    boolean nullable = keys.mayHaveNulls();
    MemorySegment validity = keys.validity();
    MemorySegment data = keys.data();
    int base = keys.base();
    switch (selection.form()) {
      case ALL -> {
        int end = selection.start() + selection.count();
        for (int row = selection.start(); row < end; row++) {
          store(hashes, row, int32Hash(nullable, validity, data, base, row), combine);
        }
      }
      case INDEXED -> {
        MemorySegment positions = selection.positionsSegment();
        int count = (int) selection.selectedCount();
        for (int i = 0; i < count; i++) {
          int row = positions.get(INT_LE, (long) i << 2);
          store(hashes, row, int32Hash(nullable, validity, data, base, row), combine);
        }
      }
      case BITMASK -> {
        MemorySegment words = selection.bitmaskWords();
        int wordCount = (int) ((selection.domainCount() + 63L) >>> 6);
        for (int w = 0; w < wordCount; w++) {
          long word = words.get(LONG_LE, (long) w << 3);
          while (word != 0) {
            int row = (w << 6) + Long.numberOfTrailingZeros(word);
            word &= word - 1;
            store(hashes, row, int32Hash(nullable, validity, data, base, row), combine);
          }
        }
      }
    }
  }

  private static long int32Hash(
      boolean nullable, MemorySegment validity, MemorySegment data, int base, int row) {
    if (isNull(nullable, validity, base, row)) {
      return StringKernels.NULL_HASH;
    }
    // The int-to-long conversion is the native sign extension to uint64_t.
    return StringKernels.murmurHash64(data.get(INT_LE, ((long) base + row) << 2));
  }

  private static void hashString(
      VectorView keys, SelectionVector selection, VectorView hashes, boolean combine) {
    boolean nullable = keys.mayHaveNulls();
    MemorySegment validity = keys.validity();
    int base = keys.base();
    switch (selection.form()) {
      case ALL -> {
        int end = selection.start() + selection.count();
        for (int row = selection.start(); row < end; row++) {
          store(hashes, row, stringHash(nullable, validity, base, keys, row), combine);
        }
      }
      case INDEXED -> {
        MemorySegment positions = selection.positionsSegment();
        int count = (int) selection.selectedCount();
        for (int i = 0; i < count; i++) {
          int row = positions.get(INT_LE, (long) i << 2);
          store(hashes, row, stringHash(nullable, validity, base, keys, row), combine);
        }
      }
      case BITMASK -> {
        MemorySegment words = selection.bitmaskWords();
        int wordCount = (int) ((selection.domainCount() + 63L) >>> 6);
        for (int w = 0; w < wordCount; w++) {
          long word = words.get(LONG_LE, (long) w << 3);
          while (word != 0) {
            int row = (w << 6) + Long.numberOfTrailingZeros(word);
            word &= word - 1;
            store(hashes, row, stringHash(nullable, validity, base, keys, row), combine);
          }
        }
      }
    }
  }

  /** The string hash of a selected row; the segment range check rejects corrupt offsets. */
  private static long stringHash(
      boolean nullable, MemorySegment validity, int base, VectorView keys, int row) {
    if (isNull(nullable, validity, base, row)) {
      return StringKernels.NULL_HASH;
    }
    long start = keys.utf8Start(row);
    long end = keys.utf8End(row);
    if (end < start || end - start > Integer.MAX_VALUE) {
      throw new IllegalStateException(
          "UTF-8 offsets [" + start + ", " + end + ") of row " + row + " are not ordered");
    }
    return StringKernels.hash(keys.data(), start, (int) (end - start), null);
  }

  private static void hashInternalId(
      VectorView keys, SelectionVector selection, VectorView hashes, boolean combine) {
    boolean nullable = keys.mayHaveNulls();
    MemorySegment validity = keys.validity();
    MemorySegment tableIds = keys.tableIds();
    MemorySegment offsets = keys.idOffsets();
    int base = keys.base();
    switch (selection.form()) {
      case ALL -> {
        int end = selection.start() + selection.count();
        for (int row = selection.start(); row < end; row++) {
          store(hashes, row, idHash(nullable, validity, tableIds, offsets, base, row), combine);
        }
      }
      case INDEXED -> {
        MemorySegment positions = selection.positionsSegment();
        int count = (int) selection.selectedCount();
        for (int i = 0; i < count; i++) {
          int row = positions.get(INT_LE, (long) i << 2);
          store(hashes, row, idHash(nullable, validity, tableIds, offsets, base, row), combine);
        }
      }
      case BITMASK -> {
        MemorySegment words = selection.bitmaskWords();
        int wordCount = (int) ((selection.domainCount() + 63L) >>> 6);
        for (int w = 0; w < wordCount; w++) {
          long word = words.get(LONG_LE, (long) w << 3);
          while (word != 0) {
            int row = (w << 6) + Long.numberOfTrailingZeros(word);
            word &= word - 1;
            store(hashes, row, idHash(nullable, validity, tableIds, offsets, base, row), combine);
          }
        }
      }
    }
  }

  private static long idHash(
      boolean nullable,
      MemorySegment validity,
      MemorySegment tableIds,
      MemorySegment offsets,
      int base,
      int row) {
    if (isNull(nullable, validity, base, row)) {
      return StringKernels.NULL_HASH;
    }
    long byteOffset = ((long) base + row) << 3;
    return StringKernels.murmurHash64(offsets.get(LONG_LE, byteOffset))
        ^ StringKernels.murmurHash64(tableIds.get(LONG_LE, byteOffset));
  }
}
