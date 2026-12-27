package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.storage.HashIndex.ArrayGeometry;
import io.github.semyonsinchenko.ladybug4j.storage.HashIndex.Header;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexInfo;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexStorageEntry;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexStorageInfo;
import io.github.semyonsinchenko.ladybug4j.storage.model.PageRange;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Structural loader for one v0.22.1 primary hash index. It reads the two sub-index header pages and
 * the disk-array collection header chain, validates every used PIP/array page and header invariant,
 * then publishes a {@link HashIndex}. Slot records stay lazy.
 *
 * <p>Native counterparts: {@code PrimaryKeyIndex} construction in {@code
 * src/storage/index/hash_index.cpp}, {@code DiskArrayCollection} loading in {@code
 * src/storage/disk_array_collection.cpp}, and {@code DiskArrayInternal} PIP traversal.
 */
final class HashIndexLoader {

  private HashIndexLoader() {}

  static HashIndex load(
      IndexInfo info,
      IndexStorageInfo.Hash storageInfo,
      IndexKeyEncoding keyType,
      long cardinality,
      PageFile file,
      MemoryScope scope,
      IndexMetrics metrics) {
    HashIndexLayout layout = HashIndexLayout.of(keyType);
    IndexCancellation.check(scope);
    if (storageInfo.isEmpty()) {
      return HashIndex.empty(info, file, scope, cardinality, metrics);
    }
    int first = storageInfo.firstHeaderPage();
    HashIndexLayout.requirePage("hash index header", first, file.filePageCount());
    HashIndexLayout.requirePage("hash index header", first + 1, file.filePageCount());

    Header[] headers = new Header[HashIndexLayout.SUB_INDEXES];
    IndexCancellation.check(scope);
    // The header pages are consecutive: one request reads them all.
    byte[] headerPages =
        IndexPageReader.readPages(file, first, HashIndexLayout.HEADER_PAGES, metrics);
    for (int pageOffset = 0; pageOffset < HashIndexLayout.HEADER_PAGES; pageOffset++) {
      int pageStart = pageOffset * NativeFormat.PAGE_SIZE;
      for (int i = 0; i < HashIndexLayout.HEADERS_PER_PAGE; i++) {
        int subIndex = pageOffset * HashIndexLayout.HEADERS_PER_PAGE + i;
        int offset = pageStart + i * 32;
        long nextSplit = readLong(headerPages, offset);
        long numEntries = readLong(headerPages, offset + 8);
        long firstFree = readLong(headerPages, offset + 16);
        int level = headerPages[offset + 24] & 0xFF;
        if (level > 63) {
          throw new FormatException(
              "hash sub-index "
                  + subIndexLocation(first, subIndex)
                  + " has impossible current level "
                  + level);
        }
        if (nextSplit < 0 || (level < 63 && nextSplit >= (1L << level))) {
          throw new FormatException(
              "hash sub-index "
                  + subIndexLocation(first, subIndex)
                  + " has impossible next split "
                  + nextSplit
                  + " at level "
                  + level);
        }
        headers[subIndex] = new Header(nextSplit, numEntries, firstFree, level);
      }
    }

    List<Integer> collectionPages = new ArrayList<>();
    List<long[]> diskHeaders = new ArrayList<>(HashIndexLayout.DISK_ARRAYS);
    int collectionPage = first + HashIndexLayout.HEADER_PAGES;
    Set<Integer> seenCollection = new HashSet<>();
    while (collectionPage != HashIndexLayout.INVALID_PAGE) {
      IndexCancellation.check(scope);
      HashIndexLayout.requirePage("disk-array header", collectionPage, file.filePageCount());
      if (!seenCollection.add(collectionPage)) {
        throw new FormatException("disk-array header chain cycles at page " + collectionPage);
      }
      collectionPages.add(collectionPage);
      byte[] page = IndexPageReader.readPage(file, collectionPage, metrics);
      int count = readInt(page, HashIndexLayout.DISK_ARRAY_HEADERS_PER_PAGE * 16 + 4);
      if (count < 0 || count > HashIndexLayout.DISK_ARRAY_HEADERS_PER_PAGE) {
        throw new FormatException(
            "disk-array header page " + collectionPage + " holds " + count + " headers");
      }
      for (int i = 0; i < count; i++) {
        int offset = i * 16;
        long numElements = readLong(page, offset);
        int firstPip = readInt(page, offset + 8);
        if (numElements < 0) {
          throw new FormatException(
              "disk-array header " + diskHeaders.size() + " declares negative elements");
        }
        diskHeaders.add(new long[] {numElements, firstPip});
      }
      collectionPage = readInt(page, HashIndexLayout.DISK_ARRAY_HEADERS_PER_PAGE * 16);
      // Native DiskArrayCollection::getDiskArray addresses header i as page i / 255, slot
      // i % 255, so every page except the last must be full or later arrays would shift.
      if (collectionPage != HashIndexLayout.INVALID_PAGE
          && count != HashIndexLayout.DISK_ARRAY_HEADERS_PER_PAGE) {
        throw new FormatException(
            "disk-array header page "
                + collectionPages.getLast()
                + " holds "
                + count
                + " headers but links to page "
                + collectionPage
                + "; only the last header page may be partial");
      }
    }
    if (diskHeaders.size() != HashIndexLayout.DISK_ARRAYS) {
      throw new FormatException(
          "hash index exposes "
              + diskHeaders.size()
              + " disk arrays, expected "
              + HashIndexLayout.DISK_ARRAYS);
    }

    ArrayGeometry[] arrays = new ArrayGeometry[HashIndexLayout.DISK_ARRAYS];
    for (int arrayIndex = 0; arrayIndex < arrays.length; arrayIndex++) {
      IndexCancellation.check(scope);
      long numElements = diskHeaders.get(arrayIndex)[0];
      int firstPip = (int) diskHeaders.get(arrayIndex)[1];
      long neededPages = HashIndexLayout.arrayPageCount(numElements, layout.elementsPerPage());
      if (neededPages > file.filePageCount()) {
        throw new FormatException(
            "disk array "
                + arrayIndex
                + " needs "
                + neededPages
                + " pages but the file holds "
                + file.filePageCount());
      }
      if (neededPages > Integer.MAX_VALUE) {
        throw new FormatException("disk array " + arrayIndex + " has too many array pages");
      }
      int[] pages = new int[(int) neededPages];
      if (neededPages == 0) {
        if (firstPip != HashIndexLayout.INVALID_PAGE) {
          throw new FormatException(
              "empty disk array " + arrayIndex + " names PIP page " + firstPip);
        }
      } else {
        if (firstPip == HashIndexLayout.INVALID_PAGE) {
          throw new FormatException(
              "disk array " + arrayIndex + " has " + numElements + " elements but no PIP");
        }
        int pip = firstPip;
        Set<Integer> seenPips = new HashSet<>();
        int pipIndex = 0;
        int filled = 0;
        while (filled < pages.length) {
          IndexCancellation.check(scope);
          HashIndexLayout.requirePage("disk array PIP", pip, file.filePageCount());
          if (!seenPips.add(pip)) {
            throw new FormatException(
                "disk array " + arrayIndex + " PIP chain cycles at page " + pip);
          }
          byte[] pipPage = IndexPageReader.readPage(file, pip, metrics);
          int usedInPip = Math.min(HashIndexLayout.PIP_PAGE_INDICES, pages.length - filled);
          for (int i = 0; i < usedInPip; i++) {
            int pageIdx = readInt(pipPage, 4 + i * 4);
            HashIndexLayout.requirePage("disk array page", pageIdx, file.filePageCount());
            pages[filled++] = pageIdx;
          }
          for (int i = usedInPip; i < HashIndexLayout.PIP_PAGE_INDICES; i++) {
            int unused = readInt(pipPage, 4 + i * 4);
            if (unused != HashIndexLayout.INVALID_PAGE) {
              throw new FormatException(
                  "disk array "
                      + arrayIndex
                      + " PIP "
                      + pip
                      + " has an unexpected page at slot "
                      + i);
            }
          }
          pip = readInt(pipPage, 0);
          pipIndex++;
          if (filled < pages.length) {
            if (pip == HashIndexLayout.INVALID_PAGE) {
              throw new FormatException(
                  "disk array " + arrayIndex + " PIP chain ends before its pages");
            }
          } else if (pip != HashIndexLayout.INVALID_PAGE) {
            throw new FormatException(
                "disk array " + arrayIndex + " PIP chain has extra pages after " + pipIndex);
          }
        }
      }
      arrays[arrayIndex] = new ArrayGeometry(arrayIndex, numElements, pages);
    }

    for (int subIndex = 0; subIndex < HashIndexLayout.SUB_INDEXES; subIndex++) {
      Header header = headers[subIndex];
      ArrayGeometry primary = arrays[subIndex];
      ArrayGeometry overflow = arrays[HashIndexLayout.SUB_INDEXES + subIndex];
      long capacity;
      try {
        capacity =
            Math.multiplyExact(
                Math.addExact(primary.numElements, overflow.numElements), layout.slotCapacity());
      } catch (ArithmeticException overflowCapacity) {
        throw new FormatException(
            "hash sub-index "
                + subIndexLocation(first, subIndex)
                + " capacity overflows a signed 64-bit count");
      }
      if (header.numEntries < 0 || header.numEntries > capacity) {
        throw new FormatException(
            "hash sub-index "
                + subIndexLocation(first, subIndex)
                + " declares "
                + header.numEntries
                + " entries with capacity "
                + capacity);
      }
      long slotsAtLevel = header.currentLevel >= 63 ? Long.MIN_VALUE : 1L << header.currentLevel;
      if (header.numEntries == 0 && primary.numElements == 0) {
        if (header.currentLevel != 1 || header.nextSplitSlotId != 0) {
          throw new FormatException(
              "empty hash sub-index "
                  + subIndexLocation(first, subIndex)
                  + " has impossible level/split");
        }
      } else {
        if (header.currentLevel >= 63 || slotsAtLevel > primary.numElements) {
          throw new FormatException(
              "hash sub-index "
                  + subIndexLocation(first, subIndex)
                  + " requires "
                  + Long.toUnsignedString(slotsAtLevel)
                  + " primary slots but has "
                  + primary.numElements);
        }
        if (header.nextSplitSlotId > primary.numElements - slotsAtLevel) {
          throw new FormatException(
              "hash sub-index "
                  + subIndexLocation(first, subIndex)
                  + " next split "
                  + header.nextSplitSlotId
                  + " leaves its "
                  + primary.numElements
                  + " primary slots");
        }
      }
      if (header.firstFreeOverflowSlotId != HashIndexLayout.INVALID_OVERFLOW_SLOT
          && (header.firstFreeOverflowSlotId < 0
              || header.firstFreeOverflowSlotId >= overflow.numElements)) {
        throw new FormatException(
            "hash sub-index "
                + subIndexLocation(first, subIndex)
                + " first free overflow slot "
                + header.firstFreeOverflowSlotId
                + " leaves its overflow array");
      }
    }
    List<IndexStorageEntry> entries = new ArrayList<>();
    PageRange headerRange = storageInfo.headerPages();
    entries.add(
        new IndexStorageEntry(
            "hash_index_headers",
            headerRange,
            (long) headerRange.numPages() * NativeFormat.PAGE_SIZE));
    for (int page : collectionPages) {
      entries.add(
          new IndexStorageEntry(
              "disk_array_headers", PageRange.exact(page), NativeFormat.PAGE_SIZE));
    }
    for (ArrayGeometry array : arrays) {
      String component =
          array.index < HashIndexLayout.SUB_INDEXES ? "primary_slots" : "overflow_slots";
      for (int page : array.pages) {
        entries.add(
            new IndexStorageEntry(component, PageRange.exact(page), NativeFormat.PAGE_SIZE));
      }
    }
    return new HashIndex(info, layout, file, scope, cardinality, metrics, entries, headers, arrays);
  }

  /** Names a sub-index together with the header page that stores its 32-byte record. */
  private static String subIndexLocation(int firstHeaderPage, int subIndex) {
    return subIndex
        + " (header page "
        + (firstHeaderPage + subIndex / HashIndexLayout.HEADERS_PER_PAGE)
        + ")";
  }

  private static int readInt(byte[] bytes, int offset) {
    return (bytes[offset] & 0xFF)
        | ((bytes[offset + 1] & 0xFF) << 8)
        | ((bytes[offset + 2] & 0xFF) << 16)
        | ((bytes[offset + 3] & 0xFF) << 24);
  }

  private static long readLong(byte[] bytes, int offset) {
    long value = 0;
    for (int i = 0; i < 8; i++) {
      value |= (bytes[offset + i] & 0xFFL) << (i * 8);
    }
    return value;
  }
}
