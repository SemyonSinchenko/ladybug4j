package io.github.semyonsinchenko.ladybug4j.function.hash;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.Validity;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.string.StringKernelPolicy;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import jdk.incubator.vector.LongVector;
import jdk.incubator.vector.VectorMask;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

/**
 * Native {@code VectorHashFunction::computeHash} and {@code combineHash} of Ladybug {@code v0.22.1}
 * for every physical type execution can hold: {@code BOOL}, {@code INT8}-{@code INT64}, {@code
 * UINT8}-{@code UINT64}, {@code FLOAT}, {@code DOUBLE}, {@code STRING}, and {@code INTERNAL_ID}.
 * Each row hashes through the one scalar definition in {@link KeyHash}; a null key hashes to {@link
 * KeyHash#NULL}. Several keys combine left to right as {@code combine(previous, keyHash)}.
 *
 * <p>The key and the hash vector share one row domain: the hash of selected position {@code p} is
 * written at row {@code p} of the caller-owned non-nullable {@code fixedWidth(8)} hash view.
 * Unselected positions are neither read nor written. Each call dispatches once on the key type and
 * selection form and then runs a primitive loop; it allocates only the key's view shell.
 *
 * <p>{@link #computeHash(PhysicalTypeId, ValueVector, SelectionVector, VectorView, boolean)} may
 * take a Vector API path for a null-free internal-ID key over an {@code ALL} selection or a bitmask
 * at least a quarter full: {@code murmurhash64} lane-wise over the table-ID and offset buffers,
 * with selection-masked loads and stores so unselected rows are still neither read nor written, and
 * {@code mm(tableId)} folded to one broadcast constant when every selected row has one table ID.
 * Every other key, selection, and null takes the scalar loop. The hashes are identical.
 *
 * <p>Lifetime: stateless utility.
 */
public final class VectorHashFunctions {

  private static final VectorSpecies<Long> LONGS = LongVector.SPECIES_PREFERRED;

  /**
   * The machine of the stage-21 smoke measurement (design D13, D14): x86-64 Linux, JDK 25, 256-bit
   * preferred species (AVX2). There the vector internal-ID path made a 2048-row batch 39 to 55
   * percent shorter, above the 10 percent margin. No other machine has a measurement.
   */
  public static final StringKernelPolicy.MachineFacts VECTOR_ID_HASH_MEASURED =
      new StringKernelPolicy.MachineFacts("x86_64-linux", 25, 256);

  /**
   * Whether hash joins take the vector internal-ID path by default on the running machine: only
   * where the machine facts equal {@link #VECTOR_ID_HASH_MEASURED}. Every other machine, such as
   * one with 128- or 512-bit species, defaults to the scalar path. {@code ExecutionOptions} can
   * switch it per execution.
   */
  public static final boolean VECTOR_ID_HASH_DEFAULT =
      vectorIdHashMeasured(
          new StringKernelPolicy.MachineFacts(
              StringKernelPolicy.currentMachineFacts().cpu(),
              Runtime.version().feature(),
              LONGS.vectorBitSize()));

  private VectorHashFunctions() {}

  /** Whether {@code machine} has a measurement that recorded a benefit of the vector ID path. */
  public static boolean vectorIdHashMeasured(StringKernelPolicy.MachineFacts machine) {
    return VECTOR_ID_HASH_MEASURED.equals(machine);
  }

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
    hash(keyType, key, selection, hashOut, false, false);
  }

  /**
   * {@link #computeHash(PhysicalTypeId, ValueVector, SelectionVector, VectorView)}, taking the
   * vector internal-ID path when {@code vectorIds} is set and the key and selection allow it.
   */
  public static void computeHash(
      PhysicalTypeId keyType,
      ValueVector key,
      SelectionVector selection,
      VectorView hashOut,
      boolean vectorIds) {
    hash(keyType, key, selection, hashOut, false, vectorIds);
  }

  /**
   * Replaces each selected hash in {@code hashInOut} with {@code combine(previous, keyHash)}.
   *
   * @throws IllegalArgumentException as {@link #computeHash}
   */
  public static void combineHash(
      PhysicalTypeId keyType, ValueVector key, SelectionVector selection, VectorView hashInOut) {
    hash(keyType, key, selection, hashInOut, true, false);
  }

  private static void hash(
      PhysicalTypeId keyType,
      ValueVector key,
      SelectionVector selection,
      VectorView hashes,
      boolean combine,
      boolean vectorIds) {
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
      case INT16 -> hashInt16(keys, selection, hashes, combine);
      case INT8 -> hashInt8(keys, selection, hashes, combine);
      case UINT64 -> hashUInt64(keys, selection, hashes, combine);
      case UINT32 -> hashUInt32(keys, selection, hashes, combine);
      case UINT16 -> hashUInt16(keys, selection, hashes, combine);
      case UINT8 -> hashUInt8(keys, selection, hashes, combine);
      case DOUBLE -> hashDouble(keys, selection, hashes, combine);
      case FLOAT -> hashFloat(keys, selection, hashes, combine);
      case STRING -> hashString(keys, selection, hashes, combine);
      case INTERNAL_ID -> {
        if (!(vectorIds && !combine && hashIdsVector(keys, selection, hashes))) {
          hashInternalId(keys, selection, hashes, combine);
        }
      }
      case ANY,
          INT128,
          INTERVAL,
          ALP_EXCEPTION_FLOAT,
          ALP_EXCEPTION_DOUBLE,
          UINT128,
          JSON,
          LIST,
          ARRAY,
          STRUCT,
          POINTER ->
          throw new IllegalStateException("unreachable key type " + keyType);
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
          case INT64, UINT64, DOUBLE -> fixedWidth(layout, 8);
          case INT32, UINT32, FLOAT -> fixedWidth(layout, 4);
          case INT16, UINT16 -> fixedWidth(layout, 2);
          case INT8, UINT8 -> fixedWidth(layout, 1);
          case STRING -> layout.form() == VectorLayout.Form.UTF8;
          case INTERNAL_ID -> layout.form() == VectorLayout.Form.INTERNAL_ID;
          case ANY,
              INT128,
              INTERVAL,
              ALP_EXCEPTION_FLOAT,
              ALP_EXCEPTION_DOUBLE,
              UINT128,
              JSON,
              LIST,
              ARRAY,
              STRUCT,
              POINTER ->
              throw new IllegalArgumentException("no native key kernel for type " + keyType);
        };
    if (!matches) {
      throw new IllegalArgumentException(
          "key layout " + layout + " is not the physical layout of " + keyType);
    }
  }

  private static boolean fixedWidth(VectorLayout layout, int byteWidth) {
    return layout.form() == VectorLayout.Form.FIXED_WIDTH && layout.byteWidth() == byteWidth;
  }

  /** Stores {@code keyHash}, or combines it into the stored hash, at row {@code row}. */
  private static void store(VectorView hashes, int row, long keyHash, boolean combine) {
    hashes.setLong(row, combine ? KeyHash.combine(hashes.getLong(row), keyHash) : keyHash);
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
          int row = positions.get(NativeLayouts.LE_INT, (long) i << 2);
          store(hashes, row, boolHash(nullable, validity, data, base, row), combine);
        }
      }
      case BITMASK -> {
        MemorySegment words = selection.bitmaskWords();
        int wordCount = (int) ((selection.domainCount() + 63L) >>> 6);
        for (int w = 0; w < wordCount; w++) {
          long word = words.get(NativeLayouts.LE_LONG, (long) w << 3);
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
      return KeyHash.NULL;
    }
    return KeyHash.ofBool(Validity.isValid(data, (long) base + row));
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
          int row = positions.get(NativeLayouts.LE_INT, (long) i << 2);
          store(hashes, row, int64Hash(nullable, validity, data, base, row), combine);
        }
      }
      case BITMASK -> {
        MemorySegment words = selection.bitmaskWords();
        int wordCount = (int) ((selection.domainCount() + 63L) >>> 6);
        for (int w = 0; w < wordCount; w++) {
          long word = words.get(NativeLayouts.LE_LONG, (long) w << 3);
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
      return KeyHash.NULL;
    }
    return KeyHash.ofSigned(data.get(NativeLayouts.LE_LONG, ((long) base + row) << 3));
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
          int row = positions.get(NativeLayouts.LE_INT, (long) i << 2);
          store(hashes, row, int32Hash(nullable, validity, data, base, row), combine);
        }
      }
      case BITMASK -> {
        MemorySegment words = selection.bitmaskWords();
        int wordCount = (int) ((selection.domainCount() + 63L) >>> 6);
        for (int w = 0; w < wordCount; w++) {
          long word = words.get(NativeLayouts.LE_LONG, (long) w << 3);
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
      return KeyHash.NULL;
    }
    // The int-to-long conversion is the native sign extension to uint64_t.
    return KeyHash.ofSigned(data.get(NativeLayouts.LE_INT, ((long) base + row) << 2));
  }

  private static void hashInt16(
      VectorView keys, SelectionVector selection, VectorView hashes, boolean combine) {
    boolean nullable = keys.mayHaveNulls();
    MemorySegment validity = keys.validity();
    MemorySegment data = keys.data();
    int base = keys.base();
    switch (selection.form()) {
      case ALL -> {
        int end = selection.start() + selection.count();
        for (int row = selection.start(); row < end; row++) {
          store(hashes, row, int16Hash(nullable, validity, data, base, row), combine);
        }
      }
      case INDEXED -> {
        MemorySegment positions = selection.positionsSegment();
        int count = (int) selection.selectedCount();
        for (int i = 0; i < count; i++) {
          int row = positions.get(NativeLayouts.LE_INT, (long) i << 2);
          store(hashes, row, int16Hash(nullable, validity, data, base, row), combine);
        }
      }
      case BITMASK -> {
        MemorySegment words = selection.bitmaskWords();
        int wordCount = (int) ((selection.domainCount() + 63L) >>> 6);
        for (int w = 0; w < wordCount; w++) {
          long word = words.get(NativeLayouts.LE_LONG, (long) w << 3);
          while (word != 0) {
            int row = (w << 6) + Long.numberOfTrailingZeros(word);
            word &= word - 1;
            store(hashes, row, int16Hash(nullable, validity, data, base, row), combine);
          }
        }
      }
    }
  }

  private static long int16Hash(
      boolean nullable, MemorySegment validity, MemorySegment data, int base, int row) {
    if (isNull(nullable, validity, base, row)) {
      return KeyHash.NULL;
    }
    return KeyHash.ofSigned(data.get(NativeLayouts.LE_SHORT, ((long) base + row) << 1));
  }

  private static void hashInt8(
      VectorView keys, SelectionVector selection, VectorView hashes, boolean combine) {
    boolean nullable = keys.mayHaveNulls();
    MemorySegment validity = keys.validity();
    MemorySegment data = keys.data();
    int base = keys.base();
    switch (selection.form()) {
      case ALL -> {
        int end = selection.start() + selection.count();
        for (int row = selection.start(); row < end; row++) {
          store(hashes, row, int8Hash(nullable, validity, data, base, row), combine);
        }
      }
      case INDEXED -> {
        MemorySegment positions = selection.positionsSegment();
        int count = (int) selection.selectedCount();
        for (int i = 0; i < count; i++) {
          int row = positions.get(NativeLayouts.LE_INT, (long) i << 2);
          store(hashes, row, int8Hash(nullable, validity, data, base, row), combine);
        }
      }
      case BITMASK -> {
        MemorySegment words = selection.bitmaskWords();
        int wordCount = (int) ((selection.domainCount() + 63L) >>> 6);
        for (int w = 0; w < wordCount; w++) {
          long word = words.get(NativeLayouts.LE_LONG, (long) w << 3);
          while (word != 0) {
            int row = (w << 6) + Long.numberOfTrailingZeros(word);
            word &= word - 1;
            store(hashes, row, int8Hash(nullable, validity, data, base, row), combine);
          }
        }
      }
    }
  }

  private static long int8Hash(
      boolean nullable, MemorySegment validity, MemorySegment data, int base, int row) {
    if (isNull(nullable, validity, base, row)) {
      return KeyHash.NULL;
    }
    return KeyHash.ofSigned(data.get(ValueLayout.JAVA_BYTE, (long) base + row));
  }

  private static void hashUInt64(
      VectorView keys, SelectionVector selection, VectorView hashes, boolean combine) {
    boolean nullable = keys.mayHaveNulls();
    MemorySegment validity = keys.validity();
    MemorySegment data = keys.data();
    int base = keys.base();
    switch (selection.form()) {
      case ALL -> {
        int end = selection.start() + selection.count();
        for (int row = selection.start(); row < end; row++) {
          store(hashes, row, uInt64Hash(nullable, validity, data, base, row), combine);
        }
      }
      case INDEXED -> {
        MemorySegment positions = selection.positionsSegment();
        int count = (int) selection.selectedCount();
        for (int i = 0; i < count; i++) {
          int row = positions.get(NativeLayouts.LE_INT, (long) i << 2);
          store(hashes, row, uInt64Hash(nullable, validity, data, base, row), combine);
        }
      }
      case BITMASK -> {
        MemorySegment words = selection.bitmaskWords();
        int wordCount = (int) ((selection.domainCount() + 63L) >>> 6);
        for (int w = 0; w < wordCount; w++) {
          long word = words.get(NativeLayouts.LE_LONG, (long) w << 3);
          while (word != 0) {
            int row = (w << 6) + Long.numberOfTrailingZeros(word);
            word &= word - 1;
            store(hashes, row, uInt64Hash(nullable, validity, data, base, row), combine);
          }
        }
      }
    }
  }

  private static long uInt64Hash(
      boolean nullable, MemorySegment validity, MemorySegment data, int base, int row) {
    if (isNull(nullable, validity, base, row)) {
      return KeyHash.NULL;
    }
    return KeyHash.ofUnsigned(data.get(NativeLayouts.LE_LONG, ((long) base + row) << 3));
  }

  private static void hashUInt32(
      VectorView keys, SelectionVector selection, VectorView hashes, boolean combine) {
    boolean nullable = keys.mayHaveNulls();
    MemorySegment validity = keys.validity();
    MemorySegment data = keys.data();
    int base = keys.base();
    switch (selection.form()) {
      case ALL -> {
        int end = selection.start() + selection.count();
        for (int row = selection.start(); row < end; row++) {
          store(hashes, row, uInt32Hash(nullable, validity, data, base, row), combine);
        }
      }
      case INDEXED -> {
        MemorySegment positions = selection.positionsSegment();
        int count = (int) selection.selectedCount();
        for (int i = 0; i < count; i++) {
          int row = positions.get(NativeLayouts.LE_INT, (long) i << 2);
          store(hashes, row, uInt32Hash(nullable, validity, data, base, row), combine);
        }
      }
      case BITMASK -> {
        MemorySegment words = selection.bitmaskWords();
        int wordCount = (int) ((selection.domainCount() + 63L) >>> 6);
        for (int w = 0; w < wordCount; w++) {
          long word = words.get(NativeLayouts.LE_LONG, (long) w << 3);
          while (word != 0) {
            int row = (w << 6) + Long.numberOfTrailingZeros(word);
            word &= word - 1;
            store(hashes, row, uInt32Hash(nullable, validity, data, base, row), combine);
          }
        }
      }
    }
  }

  private static long uInt32Hash(
      boolean nullable, MemorySegment validity, MemorySegment data, int base, int row) {
    if (isNull(nullable, validity, base, row)) {
      return KeyHash.NULL;
    }
    return KeyHash.ofUnsigned(
        Integer.toUnsignedLong(data.get(NativeLayouts.LE_INT, ((long) base + row) << 2)));
  }

  private static void hashUInt16(
      VectorView keys, SelectionVector selection, VectorView hashes, boolean combine) {
    boolean nullable = keys.mayHaveNulls();
    MemorySegment validity = keys.validity();
    MemorySegment data = keys.data();
    int base = keys.base();
    switch (selection.form()) {
      case ALL -> {
        int end = selection.start() + selection.count();
        for (int row = selection.start(); row < end; row++) {
          store(hashes, row, uInt16Hash(nullable, validity, data, base, row), combine);
        }
      }
      case INDEXED -> {
        MemorySegment positions = selection.positionsSegment();
        int count = (int) selection.selectedCount();
        for (int i = 0; i < count; i++) {
          int row = positions.get(NativeLayouts.LE_INT, (long) i << 2);
          store(hashes, row, uInt16Hash(nullable, validity, data, base, row), combine);
        }
      }
      case BITMASK -> {
        MemorySegment words = selection.bitmaskWords();
        int wordCount = (int) ((selection.domainCount() + 63L) >>> 6);
        for (int w = 0; w < wordCount; w++) {
          long word = words.get(NativeLayouts.LE_LONG, (long) w << 3);
          while (word != 0) {
            int row = (w << 6) + Long.numberOfTrailingZeros(word);
            word &= word - 1;
            store(hashes, row, uInt16Hash(nullable, validity, data, base, row), combine);
          }
        }
      }
    }
  }

  private static long uInt16Hash(
      boolean nullable, MemorySegment validity, MemorySegment data, int base, int row) {
    if (isNull(nullable, validity, base, row)) {
      return KeyHash.NULL;
    }
    return KeyHash.ofUnsigned(
        Short.toUnsignedLong(data.get(NativeLayouts.LE_SHORT, ((long) base + row) << 1)));
  }

  private static void hashUInt8(
      VectorView keys, SelectionVector selection, VectorView hashes, boolean combine) {
    boolean nullable = keys.mayHaveNulls();
    MemorySegment validity = keys.validity();
    MemorySegment data = keys.data();
    int base = keys.base();
    switch (selection.form()) {
      case ALL -> {
        int end = selection.start() + selection.count();
        for (int row = selection.start(); row < end; row++) {
          store(hashes, row, uInt8Hash(nullable, validity, data, base, row), combine);
        }
      }
      case INDEXED -> {
        MemorySegment positions = selection.positionsSegment();
        int count = (int) selection.selectedCount();
        for (int i = 0; i < count; i++) {
          int row = positions.get(NativeLayouts.LE_INT, (long) i << 2);
          store(hashes, row, uInt8Hash(nullable, validity, data, base, row), combine);
        }
      }
      case BITMASK -> {
        MemorySegment words = selection.bitmaskWords();
        int wordCount = (int) ((selection.domainCount() + 63L) >>> 6);
        for (int w = 0; w < wordCount; w++) {
          long word = words.get(NativeLayouts.LE_LONG, (long) w << 3);
          while (word != 0) {
            int row = (w << 6) + Long.numberOfTrailingZeros(word);
            word &= word - 1;
            store(hashes, row, uInt8Hash(nullable, validity, data, base, row), combine);
          }
        }
      }
    }
  }

  private static long uInt8Hash(
      boolean nullable, MemorySegment validity, MemorySegment data, int base, int row) {
    if (isNull(nullable, validity, base, row)) {
      return KeyHash.NULL;
    }
    return KeyHash.ofUnsigned(
        Byte.toUnsignedLong(data.get(ValueLayout.JAVA_BYTE, (long) base + row)));
  }

  private static void hashDouble(
      VectorView keys, SelectionVector selection, VectorView hashes, boolean combine) {
    boolean nullable = keys.mayHaveNulls();
    MemorySegment validity = keys.validity();
    MemorySegment data = keys.data();
    int base = keys.base();
    switch (selection.form()) {
      case ALL -> {
        int end = selection.start() + selection.count();
        for (int row = selection.start(); row < end; row++) {
          store(hashes, row, doubleHash(nullable, validity, data, base, row), combine);
        }
      }
      case INDEXED -> {
        MemorySegment positions = selection.positionsSegment();
        int count = (int) selection.selectedCount();
        for (int i = 0; i < count; i++) {
          int row = positions.get(NativeLayouts.LE_INT, (long) i << 2);
          store(hashes, row, doubleHash(nullable, validity, data, base, row), combine);
        }
      }
      case BITMASK -> {
        MemorySegment words = selection.bitmaskWords();
        int wordCount = (int) ((selection.domainCount() + 63L) >>> 6);
        for (int w = 0; w < wordCount; w++) {
          long word = words.get(NativeLayouts.LE_LONG, (long) w << 3);
          while (word != 0) {
            int row = (w << 6) + Long.numberOfTrailingZeros(word);
            word &= word - 1;
            store(hashes, row, doubleHash(nullable, validity, data, base, row), combine);
          }
        }
      }
    }
  }

  private static long doubleHash(
      boolean nullable, MemorySegment validity, MemorySegment data, int base, int row) {
    if (isNull(nullable, validity, base, row)) {
      return KeyHash.NULL;
    }
    return KeyHash.ofDouble(data.get(NativeLayouts.LE_DOUBLE, ((long) base + row) << 3));
  }

  private static void hashFloat(
      VectorView keys, SelectionVector selection, VectorView hashes, boolean combine) {
    boolean nullable = keys.mayHaveNulls();
    MemorySegment validity = keys.validity();
    MemorySegment data = keys.data();
    int base = keys.base();
    switch (selection.form()) {
      case ALL -> {
        int end = selection.start() + selection.count();
        for (int row = selection.start(); row < end; row++) {
          store(hashes, row, floatHash(nullable, validity, data, base, row), combine);
        }
      }
      case INDEXED -> {
        MemorySegment positions = selection.positionsSegment();
        int count = (int) selection.selectedCount();
        for (int i = 0; i < count; i++) {
          int row = positions.get(NativeLayouts.LE_INT, (long) i << 2);
          store(hashes, row, floatHash(nullable, validity, data, base, row), combine);
        }
      }
      case BITMASK -> {
        MemorySegment words = selection.bitmaskWords();
        int wordCount = (int) ((selection.domainCount() + 63L) >>> 6);
        for (int w = 0; w < wordCount; w++) {
          long word = words.get(NativeLayouts.LE_LONG, (long) w << 3);
          while (word != 0) {
            int row = (w << 6) + Long.numberOfTrailingZeros(word);
            word &= word - 1;
            store(hashes, row, floatHash(nullable, validity, data, base, row), combine);
          }
        }
      }
    }
  }

  private static long floatHash(
      boolean nullable, MemorySegment validity, MemorySegment data, int base, int row) {
    if (isNull(nullable, validity, base, row)) {
      return KeyHash.NULL;
    }
    return KeyHash.ofFloat(data.get(NativeLayouts.LE_FLOAT, ((long) base + row) << 2));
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
          int row = positions.get(NativeLayouts.LE_INT, (long) i << 2);
          store(hashes, row, stringHash(nullable, validity, base, keys, row), combine);
        }
      }
      case BITMASK -> {
        MemorySegment words = selection.bitmaskWords();
        int wordCount = (int) ((selection.domainCount() + 63L) >>> 6);
        for (int w = 0; w < wordCount; w++) {
          long word = words.get(NativeLayouts.LE_LONG, (long) w << 3);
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
      return KeyHash.NULL;
    }
    long start = keys.utf8Start(row);
    long end = keys.utf8End(row);
    if (end < start || end - start > Integer.MAX_VALUE) {
      throw new IllegalStateException(
          "UTF-8 offsets [" + start + ", " + end + ") of row " + row + " are not ordered");
    }
    return KeyHash.ofString(keys.data(), start, (int) (end - start));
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
          int row = positions.get(NativeLayouts.LE_INT, (long) i << 2);
          store(hashes, row, idHash(nullable, validity, tableIds, offsets, base, row), combine);
        }
      }
      case BITMASK -> {
        MemorySegment words = selection.bitmaskWords();
        int wordCount = (int) ((selection.domainCount() + 63L) >>> 6);
        for (int w = 0; w < wordCount; w++) {
          long word = words.get(NativeLayouts.LE_LONG, (long) w << 3);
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
      return KeyHash.NULL;
    }
    long byteOffset = ((long) base + row) << 3;
    return KeyHash.ofInternalId(
        tableIds.get(NativeLayouts.LE_LONG, byteOffset),
        offsets.get(NativeLayouts.LE_LONG, byteOffset));
  }

  /**
   * The vector internal-ID path over rows {@code [from, to)}, or {@code false} when the key may
   * have nulls or the selection is indexed or sparse, before anything is written.
   */
  private static boolean hashIdsVector(
      VectorView keys, SelectionVector selection, VectorView hashes) {
    if (keys.mayHaveNulls()) {
      return false;
    }
    MemorySegment words = null;
    int from = 0;
    int to = 0;
    switch (selection.form()) {
      case ALL -> {
        from = selection.start();
        to = from + selection.count();
      }
      case BITMASK -> {
        if (selection.selectedCount() * 4 < selection.domainCount()) {
          return false;
        }
        words = selection.bitmaskWords();
        from = 0;
        to = selection.lastPosition() + 1;
      }
      case INDEXED -> {
        return false;
      }
    }
    if (from >= to) {
      return true;
    }
    MemorySegment tableIds = keys.tableIds();
    MemorySegment offsets = keys.idOffsets();
    MemorySegment out = hashes.data();
    long keyBase = (long) keys.base() << 3;
    long outBase = (long) hashes.base() << 3;
    int first = words == null ? from : firstSelected(words);
    long table = tableIds.get(NativeLayouts.LE_LONG, keyBase + ((long) first << 3));
    if (sameTable(tableIds, keyBase, words, from, to, table)) {
      long tableHash = KeyHash.murmur64(table);
      if (words == null) {
        hashAllSingleTable(offsets, out, keyBase, outBase, from, to, tableHash);
      } else {
        hashMaskedSingleTable(offsets, out, keyBase, outBase, words, to, tableHash);
      }
    } else if (words == null) {
      hashAll(tableIds, offsets, out, keyBase, outBase, from, to);
    } else {
      hashMasked(tableIds, offsets, out, keyBase, outBase, words, to);
    }
    return true;
  }

  /** Whether every selected row of {@code [from, to)} has table ID {@code table}. */
  private static boolean sameTable(
      MemorySegment tableIds, long keyBase, MemorySegment words, int from, int to, long table) {
    int lanes = LONGS.length();
    int row = from;
    if (words == null) {
      for (; row + lanes <= to; row += lanes) {
        LongVector tables =
            LongVector.fromMemorySegment(
                LONGS, tableIds, keyBase + ((long) row << 3), NativeLayouts.ORDER);
        if (tables.compare(VectorOperators.NE, table).anyTrue()) {
          return false;
        }
      }
      for (; row < to; row++) {
        if (tableIds.get(NativeLayouts.LE_LONG, keyBase + ((long) row << 3)) != table) {
          return false;
        }
      }
      return true;
    }
    for (; row < to; row += lanes) {
      VectorMask<Long> active = selected(words, row, to);
      LongVector tables =
          LongVector.fromMemorySegment(
              LONGS, tableIds, keyBase + ((long) row << 3), NativeLayouts.ORDER, active);
      if (tables.compare(VectorOperators.NE, table, active).anyTrue()) {
        return false;
      }
    }
    return true;
  }

  private static void hashAllSingleTable(
      MemorySegment offsets,
      MemorySegment out,
      long keyBase,
      long outBase,
      int from,
      int to,
      long tableHash) {
    int lanes = LONGS.length();
    int row = from;
    for (; row + lanes <= to; row += lanes) {
      long at = (long) row << 3;
      murmur(LongVector.fromMemorySegment(LONGS, offsets, keyBase + at, NativeLayouts.ORDER))
          .lanewise(VectorOperators.XOR, tableHash)
          .intoMemorySegment(out, outBase + at, NativeLayouts.ORDER);
    }
    for (; row < to; row++) {
      long at = (long) row << 3;
      out.set(
          NativeLayouts.LE_LONG,
          outBase + at,
          KeyHash.murmur64(offsets.get(NativeLayouts.LE_LONG, keyBase + at)) ^ tableHash);
    }
  }

  private static void hashAll(
      MemorySegment tableIds,
      MemorySegment offsets,
      MemorySegment out,
      long keyBase,
      long outBase,
      int from,
      int to) {
    int lanes = LONGS.length();
    int row = from;
    for (; row + lanes <= to; row += lanes) {
      long at = (long) row << 3;
      murmur(LongVector.fromMemorySegment(LONGS, offsets, keyBase + at, NativeLayouts.ORDER))
          .lanewise(
              VectorOperators.XOR,
              murmur(
                  LongVector.fromMemorySegment(LONGS, tableIds, keyBase + at, NativeLayouts.ORDER)))
          .intoMemorySegment(out, outBase + at, NativeLayouts.ORDER);
    }
    for (; row < to; row++) {
      long at = (long) row << 3;
      out.set(
          NativeLayouts.LE_LONG,
          outBase + at,
          KeyHash.ofInternalId(
              tableIds.get(NativeLayouts.LE_LONG, keyBase + at),
              offsets.get(NativeLayouts.LE_LONG, keyBase + at)));
    }
  }

  private static void hashMaskedSingleTable(
      MemorySegment offsets,
      MemorySegment out,
      long keyBase,
      long outBase,
      MemorySegment words,
      int to,
      long tableHash) {
    int lanes = LONGS.length();
    for (int row = 0; row < to; row += lanes) {
      VectorMask<Long> active = selected(words, row, to);
      long at = (long) row << 3;
      murmur(
              LongVector.fromMemorySegment(
                  LONGS, offsets, keyBase + at, NativeLayouts.ORDER, active))
          .lanewise(VectorOperators.XOR, tableHash)
          .intoMemorySegment(out, outBase + at, NativeLayouts.ORDER, active);
    }
  }

  private static void hashMasked(
      MemorySegment tableIds,
      MemorySegment offsets,
      MemorySegment out,
      long keyBase,
      long outBase,
      MemorySegment words,
      int to) {
    int lanes = LONGS.length();
    for (int row = 0; row < to; row += lanes) {
      VectorMask<Long> active = selected(words, row, to);
      long at = (long) row << 3;
      murmur(
              LongVector.fromMemorySegment(
                  LONGS, offsets, keyBase + at, NativeLayouts.ORDER, active))
          .lanewise(
              VectorOperators.XOR,
              murmur(
                  LongVector.fromMemorySegment(
                      LONGS, tableIds, keyBase + at, NativeLayouts.ORDER, active)))
          .intoMemorySegment(out, outBase + at, NativeLayouts.ORDER, active);
    }
  }

  /**
   * The rows of {@code [row, row + lanes)} the bitmask selects. Lane counts divide 64 and bitmask
   * rows start at 0, so a vector never spans two words; bits at or past the domain are clear.
   */
  private static VectorMask<Long> selected(MemorySegment words, int row, int to) {
    long word = words.get(NativeLayouts.LE_LONG, (long) (row >>> 6) << 3);
    return VectorMask.fromLong(LONGS, word >>> (row & 63));
  }

  private static int firstSelected(MemorySegment words) {
    for (int w = 0; ; w++) {
      long word = words.get(NativeLayouts.LE_LONG, (long) w << 3);
      if (word != 0) {
        return (w << 6) + Long.numberOfTrailingZeros(word);
      }
    }
  }

  /** {@link KeyHash#murmur64} lane-wise. */
  private static LongVector murmur(LongVector value) {
    LongVector v = value.lanewise(VectorOperators.XOR, value.lanewise(VectorOperators.LSHR, 32));
    v = v.mul(NativeFormat.MURMUR64_MULTIPLIER);
    v = v.lanewise(VectorOperators.XOR, v.lanewise(VectorOperators.LSHR, 32));
    v = v.mul(NativeFormat.MURMUR64_MULTIPLIER);
    return v.lanewise(VectorOperators.XOR, v.lanewise(VectorOperators.LSHR, 32));
  }
}
