package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexStorageInfo;
import io.github.semyonsinchenko.ladybug4j.storage.model.PageRange;

/**
 * Validated geometry of one native v0.22.1 ART tree: a page range plus the exact logical {@code
 * treeSize}. The page range is allocation geometry; the logical end is {@code treeSize}.
 */
final class ArtIndexLayout {

  private final int startPageIdx;
  private final int numPages;
  private final long treeSize;

  private ArtIndexLayout(int startPageIdx, int numPages, long treeSize) {
    this.startPageIdx = startPageIdx;
    this.numPages = numPages;
    this.treeSize = treeSize;
  }

  static ArtIndexLayout of(IndexStorageInfo.Art storageInfo, PageFile file) {
    if (storageInfo.treeSize() == 0) {
      return new ArtIndexLayout(NativeFormat.INVALID_PAGE_IDX, 0, 0);
    }
    HashIndexLayout.requirePage("ART tree", storageInfo.startPageIdx(), file.filePageCount());
    long end = (long) storageInfo.startPageIdx() + storageInfo.numPages();
    if (end > file.filePageCount()) {
      throw new FormatException(
          "ART tree range ["
              + storageInfo.startPageIdx()
              + ", "
              + end
              + ") leaves the file's "
              + file.filePageCount()
              + " pages");
    }
    if (storageInfo.treeSize() > (long) storageInfo.numPages() * NativeFormat.PAGE_SIZE) {
      throw new FormatException("ART tree size leaves its declared page range");
    }
    return new ArtIndexLayout(
        storageInfo.startPageIdx(), storageInfo.numPages(), storageInfo.treeSize());
  }

  boolean isEmpty() {
    return treeSize == 0;
  }

  int startPageIdx() {
    return startPageIdx;
  }

  int numPages() {
    return numPages;
  }

  long treeSize() {
    return treeSize;
  }

  PageRange treePages() {
    return isEmpty() ? PageRange.absent() : new PageRange(startPageIdx, numPages);
  }
}
