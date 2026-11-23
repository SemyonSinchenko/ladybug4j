package io.github.semyonsinchenko.ladybug4j.function.kernel;

import io.github.semyonsinchenko.ladybug4j.function.string.StringKernels;
import java.lang.foreign.MemorySegment;

/**
 * The per-value key hash definitions: native {@code Hash::operation} and {@code CombineHash} of
 * Ladybug {@code v0.22.1} ({@code src/include/function/hash/hash_functions.h}), one method per
 * native overload. The vector hash kernels, the hash table, the hash join, and the flat aggregate
 * key path hash through these methods, so their hashes cannot drift apart, and a generated hash
 * stage can inline them.
 *
 * <p>Integers hash as {@code murmurhash64} of the value converted to {@code uint64_t}: a signed
 * value is sign-extended, an unsigned value zero-extended; the caller widens, because the physical
 * type decides. Several keys combine left to right through {@link #combine}. The null hash stays
 * {@code NativeFormat.HASH_NULL}, which callers pass directly.
 *
 * <p>Shape rule (checked by the kernel body extractor): every {@code public static} method of a
 * {@code *Definitions} class is a definition unless its name ends in {@code Failure}. A definition
 * has primitive, {@link MemorySegment}, and {@link ErrorSink} parameters and a primitive return
 * type, and its body is zero or more allowed statements followed by exactly one final {@code
 * return}. It creates no objects, throws nothing, and calls only qualified static methods.
 */
public final class HashDefinitions {

  private HashDefinitions() {}

  public static long hashBool(boolean value) {
    return StringKernels.murmurHash64(value ? 1 : 0);
  }

  /** A signed integer of any width, already sign-extended to 64 bits. */
  public static long hashInteger(long value) {
    return StringKernels.murmurHash64(value);
  }

  /**
   * {@code -0.0} and {@code 0.0} hash alike, every NaN hashes as the canonical NaN {@code
   * 0x7ff8000000000000}, and every other value by its bits. Native hashes a NaN by its raw bits;
   * the canonical NaN hash lets grouping equality make all NaNs one key (change 135.17, D2), and
   * join equality, under which a NaN matches nothing, does not depend on it.
   */
  public static long hashDouble(double value) {
    return StringKernels.murmurHash64(value == 0 ? 0 : Double.doubleToLongBits(value));
  }

  /** As {@link #hashDouble}, over the 32 bits zero-extended to 64; a NaN as {@code 0x7fc00000}. */
  public static long hashFloat(float value) {
    return StringKernels.murmurHash64(value == 0 ? 0 : Float.floatToIntBits(value) & 0xFFFF_FFFFL);
  }

  /**
   * An {@code INT128} or {@code UINT128} value: native {@code murmurhash64(low) ^
   * murmurhash64(high)}. A decimal hashes as its physical integer type.
   */
  public static long hashInt128(long low, long high) {
    return StringKernels.murmurHash64(low) ^ StringKernels.murmurHash64(high);
  }

  /** Native {@code murmurhash64(offset) ^ murmurhash64(tableId)}. */
  public static long hashInternalId(long tableId, long offset) {
    return StringKernels.murmurHash64(offset) ^ StringKernels.murmurHash64(tableId);
  }

  /** The native string hash of {@code length} bytes at {@code offset}. */
  public static long hashString(MemorySegment bytes, long offset, int length) {
    return StringKernels.hash(bytes, offset, length, null);
  }

  /** Native {@code combineHashScalar}: folds the next key's hash into the previous keys' hash. */
  public static long combine(long previous, long keyHash) {
    return StringKernels.combineHashScalar(previous, keyHash);
  }
}
