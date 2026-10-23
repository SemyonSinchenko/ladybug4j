package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;

/**
 * The pinned v0.21.1 geometry of one native primary-hash index.
 *
 * <p>Native counterparts: {@code hash_index_utils.h} (header/disk-array constants), {@code
 * disk_array.h} ({@code DiskArrayHeader}, PIP and aligned slot stride), and {@code
 * hash_index_slot.h} ({@code SlotHeader}/{@code SlotEntry}). Every offset is computed from these
 * constants; no page layout is hard-coded in the loader.
 */
final class HashIndexLayout {

  static final int HEADER_PAGES = 2;
  static final int HEADERS_PER_PAGE = 128;
  static final int SUB_INDEXES = 256;
  static final int DISK_ARRAYS = 512;
  static final int DISK_ARRAY_HEADERS_PER_PAGE = 255;
  static final int PIP_PAGE_INDICES = 1023;
  static final int INVALID_PAGE = PageRange.INVALID_PAGE_IDX;
  static final int SLOT_BYTES = 256;
  static final int SLOT_HEADER_BYTES = 32;
  static final int FINGERPRINT_CAPACITY = 20;
  static final long INVALID_OVERFLOW_SLOT = -1L;

  private final IndexKeyType keyType;
  private final int entrySize;
  private final int slotCapacity;
  private final int slotStride;
  private final int elementsPerPage;

  private HashIndexLayout(IndexKeyType keyType) {
    this.keyType = keyType;
    this.entrySize = IndexKeyCodec.entrySize(keyType);
    this.slotCapacity = IndexKeyCodec.slotCapacity(keyType);
    this.slotStride = IndexKeyCodec.slotStride(keyType);
    this.elementsPerPage = SystemConfig.PAGE_SIZE / slotStride;
  }

  static HashIndexLayout of(IndexKeyType keyType) {
    if (keyType == null || !keyType.supportsNativeHash()) {
      throw new FormatException(
          "hash geometry is only defined for native INT64 keys, got "
              + (keyType == null ? "null" : keyType.displayName()));
    }
    return new HashIndexLayout(keyType);
  }

  IndexKeyType keyType() {
    return keyType;
  }

  int entrySize() {
    return entrySize;
  }

  int slotCapacity() {
    return slotCapacity;
  }

  int slotStride() {
    return slotStride;
  }

  int elementsPerPage() {
    return elementsPerPage;
  }

  static long headerOffset(int firstHeaderPage, int subIndex) {
    return (long) (firstHeaderPage + subIndex / HEADERS_PER_PAGE) * SystemConfig.PAGE_SIZE
        + (long) (subIndex % HEADERS_PER_PAGE) * 32;
  }

  static long diskArrayHeaderOffset(int collectionPage, int indexInPage) {
    return (long) collectionPage * SystemConfig.PAGE_SIZE + (long) indexInPage * 16;
  }

  static long collectionTailOffset(int collectionPage) {
    return (long) collectionPage * SystemConfig.PAGE_SIZE + (long) DISK_ARRAY_HEADERS_PER_PAGE * 16;
  }

  static long pipPageIndexOffset(int pipPage, int indexInPip) {
    return (long) pipPage * SystemConfig.PAGE_SIZE + 4 + (long) indexInPip * 4;
  }

  static void requirePage(String what, int page, long filePageCount) {
    if (page == 0 || page == INVALID_PAGE || page < 0 || page >= filePageCount) {
      throw new FormatException(
          what
              + " page "
              + (page & 0xFFFFFFFFL)
              + " is outside the file's "
              + filePageCount
              + " pages");
    }
  }

  static long arrayPageCount(long numElements, int elementsPerPage) {
    if (numElements < 0 || elementsPerPage <= 0) {
      throw new FormatException("invalid disk-array element/page geometry");
    }
    try {
      return Math.floorDiv(Math.addExact(numElements, elementsPerPage - 1L), elementsPerPage);
    } catch (ArithmeticException overflow) {
      throw new FormatException("disk-array page count overflows for " + numElements + " elements");
    }
  }

  static long pipCount(long arrayPageCount) {
    return (arrayPageCount + PIP_PAGE_INDICES - 1) / PIP_PAGE_INDICES;
  }

  static long slotPage(int[] arrayPages, int slotId, int elementsPerPage) {
    int arrayPage = slotId / elementsPerPage;
    if (arrayPage < 0 || arrayPage >= arrayPages.length) {
      throw new FormatException("slot " + slotId + " leaves the array page list");
    }
    return arrayPages[arrayPage];
  }
}
