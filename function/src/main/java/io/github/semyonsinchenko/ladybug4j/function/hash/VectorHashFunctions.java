package io.github.semyonsinchenko.ladybug4j.function.hash;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.Validity;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.kernel.HashDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.kernel.IntervalDefinitions;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyHashing;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyShape;
import io.github.semyonsinchenko.ladybug4j.function.row.KeyType;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;
import io.github.semyonsinchenko.ladybug4j.function.row.ValueForm;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.List;
import java.util.Locale;
import jdk.incubator.vector.LongVector;
import jdk.incubator.vector.VectorMask;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

/**
 * Native {@code VectorHashFunction::computeHash} and {@code combineHash} of Ladybug {@code v0.22.1}
 * for every physical type execution can hold: {@code BOOL}, {@code INT8}-{@code INT64}, {@code
 * UINT8}-{@code UINT64}, {@code FLOAT}, {@code DOUBLE}, {@code STRING}, and {@code INTERNAL_ID}.
 * Each row hashes through the one scalar definition in {@link HashDefinitions}; a null key hashes
 * to {@link NativeFormat#HASH_NULL}. Several keys combine left to right as {@code combine(previous,
 * keyHash)}.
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
   * The machines with a measurement: x86-64 Linux, JDK 25, with a 256-bit preferred species (AVX2,
   * a laptop smoke: a 2,048-row batch 39 to 55 percent shorter) and with a 512-bit one (AVX-512,
   * AWS c7i.4xlarge: 1,195 against 4,707 ns per batch with one table ID, 1,764 against 4,698 ns
   * with three; the record is in kernel-decisions.md). No other machine has a measurement.
   */
  public static final List<MachineFacts> VECTOR_ID_HASH_MEASURED =
      List.of(new MachineFacts("x86_64-linux", 25, 256), new MachineFacts("x86_64-linux", 25, 512));

  /**
   * Whether hash joins take the vector internal-ID path by default on the running machine: only
   * where the machine facts equal one of {@link #VECTOR_ID_HASH_MEASURED}. Every other machine,
   * such as one with 128-bit species or another architecture, defaults to the scalar path. {@code
   * ExecutionOptions} can switch it per execution.
   */
  public static final boolean VECTOR_ID_HASH_DEFAULT =
      vectorIdHashMeasured(MachineFacts.current(LONGS.vectorBitSize()));

  /**
   * The facts a vector-path measurement is valid for: the normalized architecture and OS, the JDK
   * feature release, and the preferred species width in bits.
   */
  public record MachineFacts(String cpu, int jdkFeature, int vectorBits) {
    public MachineFacts {
      if (cpu == null || cpu.isBlank() || jdkFeature <= 0 || vectorBits <= 0) {
        throw new IllegalArgumentException("invalid machine facts");
      }
    }

    /** The running machine's facts, with {@code vectorBits} from the caller's species. */
    public static MachineFacts current(int vectorBits) {
      String architecture = System.getProperty("os.arch", "unknown").toLowerCase(Locale.ROOT);
      String os = System.getProperty("os.name", "unknown").toLowerCase(Locale.ROOT);
      String normalizedOs = os.contains("linux") ? "linux" : os.replaceAll("[^a-z0-9]+", "-");
      String normalizedArchitecture =
          switch (architecture) {
            case "amd64", "x86_64" -> "x86_64";
            default -> architecture;
          };
      return new MachineFacts(
          normalizedArchitecture + "-" + normalizedOs, Runtime.version().feature(), vectorBits);
    }
  }

  private VectorHashFunctions() {}

  /** Whether {@code machine} has a measurement that recorded a benefit of the vector ID path. */
  public static boolean vectorIdHashMeasured(MachineFacts machine) {
    return VECTOR_ID_HASH_MEASURED.contains(machine);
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
      KeyType keyType, ValueVector key, SelectionVector selection, VectorView hashOut) {
    hash(keyType, key, selection, hashOut, false, false);
  }

  /**
   * {@link #computeHash(PhysicalTypeId, ValueVector, SelectionVector, VectorView)}, taking the
   * vector internal-ID path when {@code vectorIds} is set and the key and selection allow it.
   */
  public static void computeHash(
      KeyType keyType,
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
      KeyType keyType, ValueVector key, SelectionVector selection, VectorView hashInOut) {
    hash(keyType, key, selection, hashInOut, true, false);
  }

  /**
   * {@link #computeHash(KeyType, ValueVector, SelectionVector, VectorView)} over a complete key
   * shape: a scalar shape hashes through its {@link KeyType}; a nested shape hashes through {@code
   * nested}, the caller's worker-local {@link NestedValues} of that shape (ignored and may be
   * {@code null} for a scalar shape), composing the same leaf definitions and combine.
   *
   * @throws IllegalArgumentException as {@link #computeHash}, or when {@code nested} does not serve
   *     a nested {@code shape}
   */
  public static void computeHash(
      KeyShape shape,
      NestedValues nested,
      ValueVector key,
      SelectionVector selection,
      VectorView hashOut) {
    hashShape(shape, nested, key, selection, hashOut, false);
  }

  /** {@link #combineHash(KeyType, ValueVector, SelectionVector, VectorView)} over a key shape. */
  public static void combineHash(
      KeyShape shape,
      NestedValues nested,
      ValueVector key,
      SelectionVector selection,
      VectorView hashInOut) {
    hashShape(shape, nested, key, selection, hashInOut, true);
  }

  /**
   * The native hash of {@code view}'s key value at {@code position} under {@code shape}: the flat
   * key path, called once per flat key per batch.
   */
  public static long hashAt(KeyShape shape, NestedValues nested, VectorView view, int position) {
    if (!shape.nested()) {
      return KeyHashing.hashAt(shape.scalar(), view, position);
    }
    requireNested(shape, nested);
    return nested.hashAt(shape, view, position);
  }

  private static void hashShape(
      KeyShape shape,
      NestedValues nested,
      ValueVector key,
      SelectionVector selection,
      VectorView hashes,
      boolean combine) {
    if (!shape.nested()) {
      hash(shape.scalar(), key, selection, hashes, combine, false);
      return;
    }
    requireNested(shape, nested);
    requireHashView(hashes);
    VectorView keys = key.view();
    requireSelection(selection, keys, hashes);
    nested.hash(shape, keys, selection, hashes, combine);
  }

  /** Rejects nested operations that were not built for {@code shape}. */
  static void requireNested(KeyShape shape, NestedValues nested) {
    if (nested == null || nested.shape() == null || !nested.shape().equals(shape)) {
      throw new IllegalArgumentException(
          "nested key " + shape.type() + " needs its nested value operations");
    }
  }

  private static void requireHashView(VectorView hashes) {
    VectorLayout hashLayout = hashes.layout();
    if (hashLayout.form() != VectorLayout.Form.FIXED_WIDTH
        || hashLayout.byteWidth() != 8
        || hashLayout.nullable()) {
      throw new IllegalArgumentException("hashes need a non-nullable fixedWidth(8) view");
    }
  }

  private static void requireSelection(
      SelectionVector selection, VectorView keys, VectorView hashes) {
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
  }

  private static void hash(
      KeyType keyType,
      ValueVector key,
      SelectionVector selection,
      VectorView hashes,
      boolean combine,
      boolean vectorIds) {
    requireKeyLayout(keyType, key.layout());
    requireHashView(hashes);
    VectorView keys = key.view();
    requireSelection(selection, keys, hashes);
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
      case INT128, UINT128 -> hashInt128(keys, selection, hashes, combine);
      case INTERVAL -> hashInterval(keys, selection, hashes, combine);
      case DOUBLE -> hashDouble(keys, selection, hashes, combine);
      case FLOAT -> hashFloat(keys, selection, hashes, combine);
      case STRING -> hashString(keys, selection, hashes, combine);
      case INTERNAL_ID -> {
        if (!(vectorIds && !combine && hashIdsVector(keys, selection, hashes))) {
          hashInternalId(keys, selection, hashes, combine);
        }
      }
    }
  }

  /**
   * Rejects a key type outside the supported overloads, and a layout that is not that type's
   * physical layout.
   */
  static void requireKeyLayout(KeyType keyType, VectorLayout layout) {
    if (ValueForm.of(layout) != keyType.form()) {
      throw new IllegalArgumentException(
          "key layout " + layout + " is not the physical layout of " + keyType.physicalType());
    }
  }

  /** Stores {@code keyHash}, or combines it into the stored hash, at row {@code row}. */
  private static void store(VectorView hashes, int row, long keyHash, boolean combine) {
    hashes.setLong(row, combine ? HashDefinitions.combine(hashes.getLong(row), keyHash) : keyHash);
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
      return NativeFormat.HASH_NULL;
    }
    return HashDefinitions.hashBool(Validity.isValid(data, (long) base + row));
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

  /** A 128-bit key, signed or unsigned, hashes both words. */
  private static void hashInt128(
      VectorView keys, SelectionVector selection, VectorView hashes, boolean combine) {
    boolean nullable = keys.mayHaveNulls();
    MemorySegment validity = keys.validity();
    MemorySegment data = keys.data();
    int base = keys.base();
    switch (selection.form()) {
      case ALL -> {
        int end = selection.start() + selection.count();
        for (int row = selection.start(); row < end; row++) {
          store(hashes, row, int128Hash(nullable, validity, data, base, row), combine);
        }
      }
      case INDEXED -> {
        MemorySegment positions = selection.positionsSegment();
        int count = (int) selection.selectedCount();
        for (int i = 0; i < count; i++) {
          int row = positions.get(NativeLayouts.LE_INT, (long) i << 2);
          store(hashes, row, int128Hash(nullable, validity, data, base, row), combine);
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
            store(hashes, row, int128Hash(nullable, validity, data, base, row), combine);
          }
        }
      }
    }
  }

  private static long int128Hash(
      boolean nullable, MemorySegment validity, MemorySegment data, int base, int row) {
    if (isNull(nullable, validity, base, row)) {
      return NativeFormat.HASH_NULL;
    }
    long at = ((long) base + row) << 4;
    return HashDefinitions.hashInt128(
        data.get(NativeLayouts.LE_LONG, at), data.get(NativeLayouts.LE_LONG, at + 8));
  }

  private static void hashInterval(
      VectorView keys, SelectionVector selection, VectorView hashes, boolean combine) {
    boolean nullable = keys.mayHaveNulls();
    MemorySegment validity = keys.validity();
    MemorySegment data = keys.data();
    int base = keys.base();
    switch (selection.form()) {
      case ALL -> {
        int end = selection.start() + selection.count();
        for (int row = selection.start(); row < end; row++) {
          store(hashes, row, intervalHash(nullable, validity, data, base, row), combine);
        }
      }
      case INDEXED -> {
        MemorySegment positions = selection.positionsSegment();
        int count = (int) selection.selectedCount();
        for (int i = 0; i < count; i++) {
          int row = positions.get(NativeLayouts.LE_INT, (long) i << 2);
          store(hashes, row, intervalHash(nullable, validity, data, base, row), combine);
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
            store(hashes, row, intervalHash(nullable, validity, data, base, row), combine);
          }
        }
      }
    }
  }

  private static long intervalHash(
      boolean nullable, MemorySegment validity, MemorySegment data, int base, int row) {
    if (isNull(nullable, validity, base, row)) {
      return NativeFormat.HASH_NULL;
    }
    long at = ((long) base + row) << 4;
    return IntervalDefinitions.hashInterval(
        data.get(NativeLayouts.LE_LONG, at), data.get(NativeLayouts.LE_LONG, at + 8));
  }

  private static long int64Hash(
      boolean nullable, MemorySegment validity, MemorySegment data, int base, int row) {
    if (isNull(nullable, validity, base, row)) {
      return NativeFormat.HASH_NULL;
    }
    return HashDefinitions.hashInteger(data.get(NativeLayouts.LE_LONG, ((long) base + row) << 3));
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
      return NativeFormat.HASH_NULL;
    }
    // The int-to-long conversion is the native sign extension to uint64_t.
    return HashDefinitions.hashInteger(data.get(NativeLayouts.LE_INT, ((long) base + row) << 2));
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
      return NativeFormat.HASH_NULL;
    }
    return HashDefinitions.hashInteger(data.get(NativeLayouts.LE_SHORT, ((long) base + row) << 1));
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
      return NativeFormat.HASH_NULL;
    }
    return HashDefinitions.hashInteger(data.get(ValueLayout.JAVA_BYTE, (long) base + row));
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
      return NativeFormat.HASH_NULL;
    }
    return HashDefinitions.hashInteger(data.get(NativeLayouts.LE_LONG, ((long) base + row) << 3));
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
      return NativeFormat.HASH_NULL;
    }
    return HashDefinitions.hashInteger(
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
      return NativeFormat.HASH_NULL;
    }
    return HashDefinitions.hashInteger(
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
      return NativeFormat.HASH_NULL;
    }
    return HashDefinitions.hashInteger(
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
      return NativeFormat.HASH_NULL;
    }
    return HashDefinitions.hashDouble(data.get(NativeLayouts.LE_DOUBLE, ((long) base + row) << 3));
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
      return NativeFormat.HASH_NULL;
    }
    return HashDefinitions.hashFloat(data.get(NativeLayouts.LE_FLOAT, ((long) base + row) << 2));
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
      return NativeFormat.HASH_NULL;
    }
    long start = keys.utf8Start(row);
    long end = keys.utf8End(row);
    if (end < start || end - start > Integer.MAX_VALUE) {
      throw new IllegalStateException(
          "UTF-8 offsets [" + start + ", " + end + ") of row " + row + " are not ordered");
    }
    return HashDefinitions.hashString(keys.data(), start, (int) (end - start));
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
      return NativeFormat.HASH_NULL;
    }
    long byteOffset = ((long) base + row) << 3;
    return HashDefinitions.hashInternalId(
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
      long tableHash = HashDefinitions.hashInteger(table);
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
          HashDefinitions.hashInteger(offsets.get(NativeLayouts.LE_LONG, keyBase + at))
              ^ tableHash);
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
          HashDefinitions.hashInternalId(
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

  /** {@link HashDefinitions#hashInteger} lane-wise. */
  private static LongVector murmur(LongVector value) {
    LongVector v = value.lanewise(VectorOperators.XOR, value.lanewise(VectorOperators.LSHR, 32));
    v = v.mul(NativeFormat.MURMUR64_MULTIPLIER);
    v = v.lanewise(VectorOperators.XOR, v.lanewise(VectorOperators.LSHR, 32));
    v = v.mul(NativeFormat.MURMUR64_MULTIPLIER);
    return v.lanewise(VectorOperators.XOR, v.lanewise(VectorOperators.LSHR, 32));
  }
}
