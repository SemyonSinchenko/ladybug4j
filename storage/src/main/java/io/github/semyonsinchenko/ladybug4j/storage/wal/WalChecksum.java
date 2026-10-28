package io.github.semyonsinchenko.ladybug4j.storage.wal;

import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;

/**
 * The exact Ladybug {@code v0.21.1} WAL object checksum ({@code src/common/checksum.cpp}, derived
 * from DuckDB). Native objects checksum every byte between {@code onObjectBegin} and {@code
 * onObjectEnd}; the stored checksum word itself is excluded.
 *
 * <p>The algorithm is a literal port with explicit unsigned 64-bit wraparound: {@code result =
 * 5381}, every little-endian 8-byte word contributes {@code word * 0xbf58476d1ce4e5b9} under XOR,
 * and the final {@code size mod 8} bytes go through the {@code checksumRemainder} hash (multiplier
 * {@code 0xc6a4a7935bd1e995}, seed {@code 0xe17a1465}, shift 47) where the multiplier step follows
 * the byte XOR exactly as in the native fallthrough chain. Java {@code long} arithmetic wraps
 * identically to the native unsigned multiplication bit pattern, and every right shift of an
 * unsigned value is an unsigned ({@code >>>}) shift so no sign extension can corrupt the bits.
 *
 * <p>Lifetime: one instance checksums one object ({@code BATCH_LOCAL}); the static entry point is
 * stateless ({@code IMMUTABLE_PLAN}).
 */
public final class WalChecksum {

  private static final long INITIAL = 5381L;
  private static final long REMAINDER_MULTIPLIER = 0xc6a4a7935bd1e995L;
  private static final long REMAINDER_SEED = 0xe17a1465L;
  private static final int REMAINDER_SHIFT = 47;
  private static final int WORD_BYTES = 8;

  private long value = INITIAL;
  private final byte[] carry = new byte[WORD_BYTES];
  private int carried;

  /** Computes the checksum of one complete bounded region in a single call. */
  public static long compute(byte[] data, int offset, int length) {
    WalChecksum checksum = new WalChecksum();
    checksum.update(data, offset, length);
    return checksum.value();
  }

  /** Computes the checksum of one complete region. */
  public static long compute(byte[] data) {
    return compute(data, 0, data.length);
  }

  /** Streams {@code length} bytes of {@code data} into the running checksum. */
  public void update(byte[] data, int offset, int length) {
    if (offset < 0 || length < 0 || offset > data.length - length) {
      throw new IllegalArgumentException(
          "checksum region ["
              + offset
              + ", "
              + (offset + length)
              + ") exceeds array of "
              + data.length
              + " bytes");
    }
    int position = offset;
    int end = offset + length;
    if (carried > 0) {
      int fill = Math.min(WORD_BYTES - carried, length);
      System.arraycopy(data, position, carry, carried, fill);
      carried += fill;
      position += fill;
      if (carried == WORD_BYTES) {
        absorbWord(wordAt(carry, 0));
        carried = 0;
      }
    }
    while (end - position >= WORD_BYTES) {
      absorbWord(wordAt(data, position));
      position += WORD_BYTES;
    }
    while (position < end) {
      carry[carried++] = data[position++];
    }
  }

  /** Streams one whole array into the running checksum. */
  public void update(byte[] data) {
    update(data, 0, data.length);
  }

  /** The checksum of everything streamed so far. */
  public long value() {
    if (carried == 0) {
      return value;
    }
    long hash = REMAINDER_SEED ^ (carried * REMAINDER_MULTIPLIER);
    for (int i = 0; i < carried; i++) {
      hash ^= (carry[i] & 0xFFL) << (8 * i);
    }
    hash *= REMAINDER_MULTIPLIER;
    hash ^= hash >>> REMAINDER_SHIFT;
    hash *= REMAINDER_MULTIPLIER;
    hash ^= hash >>> REMAINDER_SHIFT;
    return value ^ hash;
  }

  private void absorbWord(long word) {
    value ^= word * NativeFormat.HASH_COMBINE_MULTIPLIER;
  }

  private static long wordAt(byte[] data, int position) {
    long word = 0;
    for (int i = WORD_BYTES - 1; i >= 0; i--) {
      word = (word << 8) | (data[position + i] & 0xFFL);
    }
    return word;
  }
}
