package io.github.semyonsinchenko.ladybug4j.storage.model;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.IndexType;
import java.util.Arrays;

/**
 * The decoded storage-info buffer of one index declaration.
 *
 * <p>Native counterpart: the {@code IndexStorageInfo} subclasses in {@code
 * src/include/storage/index}. Exactly two forms are established for v0.22.1: the primary hash
 * index's 8-byte {@link Hash} info and the ART index's 16-byte {@link Art} info. Every other type
 * or buffer size stays an inspectable {@link Opaque} value and is never guessed.
 */
public sealed interface IndexStorageInfo
    permits IndexStorageInfo.Hash, IndexStorageInfo.Art, IndexStorageInfo.Opaque {

  /** The storage-info form name used in reports. */
  String form();

  /** The native primary-hash storage info: two page indices. */
  record Hash(int firstHeaderPage, int overflowHeaderPage) implements IndexStorageInfo {
    public Hash {
      boolean firstInvalid = firstHeaderPage == NativeFormat.INVALID_PAGE_IDX;
      boolean overflowInvalid = overflowHeaderPage == NativeFormat.INVALID_PAGE_IDX;
      if (firstHeaderPage < NativeFormat.INVALID_PAGE_IDX
          || overflowHeaderPage < NativeFormat.INVALID_PAGE_IDX) {
        throw new FormatException("negative hash index header page index");
      }
      if (firstInvalid && !overflowInvalid) {
        throw new FormatException(
            "hash index storage info has an overflow header page but no index headers");
      }
      if (firstHeaderPage == 0 || overflowHeaderPage == 0) {
        throw new FormatException("hash index storage info names page 0, the database header");
      }
    }

    @Override
    public String form() {
      return IndexType.HASH.typeName();
    }

    /** Whether the index declares no native header pages. */
    public boolean isEmpty() {
      return firstHeaderPage == NativeFormat.INVALID_PAGE_IDX;
    }

    /** The two contiguous hash header pages. */
    public PageRange headerPages() {
      return isEmpty() ? PageRange.absent() : new PageRange(firstHeaderPage, 2);
    }
  }

  /** The native ART storage info: one page range plus the exact tree size. */
  record Art(int startPageIdx, int numPages, long treeSize) implements IndexStorageInfo {
    public Art {
      if (numPages < 0) {
        throw new FormatException("ART tree declares negative page count " + numPages);
      }
      if (treeSize < 0) {
        throw new FormatException("ART tree declares negative size " + treeSize);
      }
      boolean invalidStart = startPageIdx == NativeFormat.INVALID_PAGE_IDX;
      if (startPageIdx < NativeFormat.INVALID_PAGE_IDX) {
        throw new FormatException("ART tree declares a negative start page");
      }
      if (treeSize == 0) {
        if (numPages != 0) {
          throw new FormatException("empty ART tree declares " + numPages + " pages");
        }
      } else {
        if (invalidStart || numPages == 0) {
          throw new FormatException("ART tree declares a size but no page range");
        }
        if (startPageIdx == 0) {
          throw new FormatException("ART tree starts at page 0, the database header");
        }
        if (treeSize > (long) numPages * NativeFormat.PAGE_SIZE) {
          throw new FormatException(
              "ART tree size " + treeSize + " exceeds " + numPages + " pages");
        }
      }
    }

    @Override
    public String form() {
      return IndexType.ART.typeName();
    }

    /** The declared tree page range, or the absent range for an empty tree. */
    public PageRange treePages() {
      return treeSize == 0 ? PageRange.absent() : new PageRange(startPageIdx, numPages);
    }
  }

  /** An unestablished index type or storage-info layout retained as bounded opaque bytes. */
  record Opaque(String indexType, byte[] bytes) implements IndexStorageInfo {
    public Opaque {
      if (indexType == null || indexType.isBlank()) {
        throw new FormatException("opaque index storage info has an empty type");
      }
      bytes = bytes == null ? new byte[0] : bytes.clone();
    }

    @Override
    public String form() {
      return "OPAQUE";
    }

    @Override
    public byte[] bytes() {
      return bytes.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Opaque that
          && indexType.equals(that.indexType)
          && Arrays.equals(bytes, that.bytes);
    }

    @Override
    public int hashCode() {
      return 31 * indexType.hashCode() + Arrays.hashCode(bytes);
    }
  }
}
