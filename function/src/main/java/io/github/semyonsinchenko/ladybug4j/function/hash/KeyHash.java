package io.github.semyonsinchenko.ladybug4j.function.hash;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.function.string.StringKernels;
import java.lang.foreign.MemorySegment;

/**
 * The one scalar definition of the native key hash: {@code Hash::operation} and {@code CombineHash}
 * of Ladybug {@code v0.22.1} ({@code src/include/function/hash/hash_functions.h}), one method per
 * native overload. The vector hash kernels, the hash table, and the hash join all hash through
 * these methods, so their hashes cannot drift apart.
 *
 * <p>Integers hash as {@code murmurhash64} of the value converted to {@code uint64_t}: a signed
 * value is sign-extended ({@link #ofSigned}), an unsigned value zero-extended ({@link
 * #ofUnsigned}); the caller widens, because the physical type decides. Several keys combine left to
 * right through {@link #combine}.
 *
 * <p>Lifetime: stateless utility.
 */
public final class KeyHash {

  /** The hash of a null key: native {@code NULL_HASH}. */
  public static final long NULL = NativeFormat.HASH_NULL;

  private KeyHash() {}

  /** Native {@code murmurhash64}. */
  public static long murmur64(long value) {
    return StringKernels.murmurHash64(value);
  }

  public static long ofBool(boolean value) {
    return murmur64(value ? 1 : 0);
  }

  /** A signed integer of any width, already sign-extended to 64 bits. */
  public static long ofSigned(long value) {
    return murmur64(value);
  }

  /** An unsigned integer of any width, already zero-extended to 64 bits. */
  public static long ofUnsigned(long value) {
    return murmur64(value);
  }

  /** {@code -0.0} and {@code 0.0} hash alike; every other value, NaN included, by its raw bits. */
  public static long ofDouble(double value) {
    return murmur64(value == 0 ? 0 : Double.doubleToRawLongBits(value));
  }

  /** As {@link #ofDouble}, over the 32 raw bits zero-extended to 64. */
  public static long ofFloat(float value) {
    return murmur64(value == 0 ? 0 : Float.floatToRawIntBits(value) & 0xFFFF_FFFFL);
  }

  public static long ofInternalId(long tableId, long offset) {
    return murmur64(offset) ^ murmur64(tableId);
  }

  /** The native string hash of {@code length} bytes at {@code offset}. */
  public static long ofString(MemorySegment bytes, long offset, int length) {
    return StringKernels.hash(bytes, offset, length, null);
  }

  /** Native {@code combineHashScalar}: folds the next key's hash into the previous keys' hash. */
  public static long combine(long previous, long keyHash) {
    return StringKernels.combineHashScalar(previous, keyHash);
  }
}
