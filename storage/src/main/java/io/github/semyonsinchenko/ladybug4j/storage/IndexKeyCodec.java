package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;

/**
 * Native key encoding, hashing, and unsigned comparison shared by the hash loader, ART loader, and
 * rebuilt indexes.
 *
 * <p>Native counterparts: {@code function/hash/hash_functions.h} (murmurhash64 and string hashing),
 * {@code storage/index/hash_index_utils.h} (sub-index/fingerprint/slot derivation), and {@code
 * ArtKey::encode} in {@code storage/index/art_index.cpp} (order-preserving encoding). Values are
 * read through {@link ValueVector}'s primitive accessors and encoded into caller-owned buffers; no
 * key is converted to a Java object or a per-key array on the hot path.
 */
final class IndexKeyCodec {

  static final long NULL_HASH = 0xFFFFFFFFFFFFFFFFL;
  static final int MAX_ENCODED_KEY_BYTES = 1 << 24;
  private static final ValueLayout.OfLong LONG_LITTLE_ENDIAN =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
  private static final long MURMUR_MULTIPLIER = 0xd6e8feb86659fd93L;
  private static final long COMBINE_MULTIPLIER = 0xbf58476d1ce4e5b9L;

  private IndexKeyCodec() {}

  static long murmurHash64(long value) {
    long x = value;
    x ^= x >>> 32;
    x *= MURMUR_MULTIPLIER;
    x ^= x >>> 32;
    x *= MURMUR_MULTIPLIER;
    x ^= x >>> 32;
    return x;
  }

  static long combineHashScalar(long left, long right) {
    return left * COMBINE_MULTIPLIER ^ right;
  }

  static long hashString(MemorySegment bytes) {
    long hash = 0;
    long fullBlocks = bytes.byteSize() >>> 3;
    for (long i = 0; i < fullBlocks; i++) {
      hash = combineHashScalar(hash, murmurHash64(bytes.get(LONG_LITTLE_ENDIAN, i << 3)));
    }
    long last = 0;
    long tailOffset = fullBlocks << 3;
    int tail = (int) (bytes.byteSize() & 7);
    for (int i = 0; i < tail; i++) {
      last |= (bytes.get(ValueLayout.JAVA_BYTE, tailOffset + i) & 0xFFL) << (i << 3);
    }
    return combineHashScalar(hash, murmurHash64(last));
  }

  static long hash(ValueVector vector, int position, IndexKeyType type) {
    if (vector.isNull(position)) {
      return NULL_HASH;
    }
    return switch (type.physicalCode()) {
      case IndexKeyType.PHYSICAL_INT64 -> murmurHash64(vector.getLong(position));
      case IndexKeyType.PHYSICAL_INT32 -> murmurHash64((long) vector.getInt(position));
      case IndexKeyType.PHYSICAL_STRING -> hashString(vector.utf8Bytes(position));
      default -> throw new FormatException("unsupported hash key type " + type.displayName());
    };
  }

  static long subIndex(long hash) {
    return (hash >>> 56) & 0xFF;
  }

  static int fingerprint(long hash) {
    return (int) ((hash >>> 48) & 0xFF);
  }

  static long slotMask(int level) {
    return level >= 64 ? -1L : (1L << level) - 1;
  }

  static long primarySlot(long hash, int currentLevel, long nextSplitSlotId) {
    long slot = hash & slotMask(currentLevel);
    if (slot < nextSplitSlotId) {
      slot = hash & slotMask(currentLevel + 1);
    }
    return slot;
  }

  /**
   * The byte length of the native order-preserving ART encoding of one non-null vector position:
   * the native width for integral keys, and for strings the UTF-8 length plus one escape byte per
   * {@code 0x00}/{@code 0x01} byte plus the {@code 0x00} terminator.
   */
  static int encodedLength(ValueVector vector, int position, IndexKeyType type) {
    return switch (type.physicalCode()) {
      case IndexKeyType.PHYSICAL_INT64 -> 8;
      case IndexKeyType.PHYSICAL_INT32 -> 4;
      case IndexKeyType.PHYSICAL_STRING -> encodedStringLength(vector.utf8Bytes(position));
      default -> throw new FormatException("unsupported ART key type " + type.displayName());
    };
  }

  /**
   * Writes the native order-preserving ART key of one non-null vector position into {@code
   * destination} at {@code offset}; the caller sized the destination with {@link #encodedLength}.
   * Integrals are sign-flipped big-endian; strings escape bytes {@code 0x00}/{@code 0x01} with a
   * leading {@code 0x01} and end with {@code 0x00}.
   */
  static void encodeInto(
      ValueVector vector, int position, IndexKeyType type, byte[] destination, int offset) {
    switch (type.physicalCode()) {
      case IndexKeyType.PHYSICAL_INT64 -> {
        long encoded = vector.getLong(position) ^ Long.MIN_VALUE;
        for (int i = 0; i < 8; i++) {
          destination[offset + 7 - i] = (byte) (encoded >>> (i * 8));
        }
      }
      case IndexKeyType.PHYSICAL_INT32 -> {
        int encoded = vector.getInt(position) ^ Integer.MIN_VALUE;
        for (int i = 0; i < 4; i++) {
          destination[offset + 3 - i] = (byte) (encoded >>> (i * 8));
        }
      }
      case IndexKeyType.PHYSICAL_STRING -> {
        MemorySegment utf8 = vector.utf8Bytes(position);
        int out = offset;
        for (long i = 0; i < utf8.byteSize(); i++) {
          byte b = utf8.get(ValueLayout.JAVA_BYTE, i);
          if (b == 0 || b == 1) {
            destination[out++] = 1;
          }
          destination[out++] = b;
        }
        destination[out] = 0;
      }
      default -> throw new FormatException("unsupported ART key type " + type.displayName());
    }
  }

  private static int encodedStringLength(MemorySegment utf8) {
    long length = utf8.byteSize() + 1;
    for (long i = 0; i < utf8.byteSize(); i++) {
      byte b = utf8.get(ValueLayout.JAVA_BYTE, i);
      if (b == 0 || b == 1) {
        length++;
      }
    }
    if (length > MAX_ENCODED_KEY_BYTES) {
      throw new IllegalArgumentException(
          "encoded string key of " + length + " bytes exceeds " + MAX_ENCODED_KEY_BYTES);
    }
    return (int) length;
  }

  static int compareUnsigned(byte[] left, int leftLength, byte[] right, int rightLength) {
    int common = Math.min(leftLength, rightLength);
    for (int i = 0; i < common; i++) {
      int l = left[i] & 0xFF;
      int r = right[i] & 0xFF;
      if (l != r) {
        return l < r ? -1 : 1;
      }
    }
    return Integer.compare(leftLength, rightLength);
  }

  static int compareUnsigned(
      byte[] left, int leftOffset, int leftLength, byte[] right, int rightOffset, int rightLength) {
    int common = Math.min(leftLength, rightLength);
    for (int i = 0; i < common; i++) {
      int l = left[leftOffset + i] & 0xFF;
      int r = right[rightOffset + i] & 0xFF;
      if (l != r) {
        return l < r ? -1 : 1;
      }
    }
    return Integer.compare(leftLength, rightLength);
  }

  static long readLongLittleEndian(byte[] bytes, int offset) {
    long value = 0;
    for (int i = 0; i < 8; i++) {
      value |= (bytes[offset + i] & 0xFFL) << (i * 8);
    }
    return value;
  }

  static int readIntLittleEndian(byte[] bytes, int offset) {
    return (bytes[offset] & 0xFF)
        | ((bytes[offset + 1] & 0xFF) << 8)
        | ((bytes[offset + 2] & 0xFF) << 16)
        | ((bytes[offset + 3] & 0xFF) << 24);
  }

  /** The native hash of one fixed-width key stored little-endian in a hash slot entry. */
  static long hashStoredKey(IndexKeyType type, byte[] page, int keyOffset) {
    return switch (type.physicalCode()) {
      case IndexKeyType.PHYSICAL_INT64 -> murmurHash64(readLongLittleEndian(page, keyOffset));
      case IndexKeyType.PHYSICAL_INT32 -> murmurHash64((long) readIntLittleEndian(page, keyOffset));
      default ->
          throw new FormatException("native " + type.displayName() + " hash slots are not decoded");
    };
  }

  static boolean hashKeyEquals(
      ValueVector keys, int position, IndexKeyType type, byte[] page, int keyOffset) {
    return switch (type.physicalCode()) {
      case IndexKeyType.PHYSICAL_INT64 ->
          keys.getLong(position) == readLongLittleEndian(page, keyOffset);
      case IndexKeyType.PHYSICAL_INT32 ->
          keys.getInt(position) == readIntLittleEndian(page, keyOffset);
      case IndexKeyType.PHYSICAL_STRING ->
          throw new FormatException("native STRING hash slots are not decoded");
      default -> throw new FormatException("unsupported hash key type " + type.displayName());
    };
  }

  static int entrySize(IndexKeyType type) {
    if (type.isString()) {
      return 24;
    }
    int width = type.fixedWidth();
    if (width == 0) {
      throw new FormatException("unsupported fixed key width for " + type.displayName());
    }
    return Math.max(8, width) + 8;
  }

  static int slotCapacity(IndexKeyType type) {
    return Math.min((256 - 32) / entrySize(type), 20);
  }

  static int slotStride(IndexKeyType type) {
    int logical = 32 + slotCapacity(type) * entrySize(type);
    int stride = 1;
    while (stride < logical) {
      stride <<= 1;
    }
    return stride;
  }

  static int valueOffset(IndexKeyType type) {
    if (type.isString()) {
      return 16;
    }
    return Math.max(8, type.fixedWidth());
  }
}
